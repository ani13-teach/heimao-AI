package me.rerere.rikkahub.data.ai

import android.content.Context
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.rikkahub.data.ai.tools.ChatImageRequest
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProviderForRequest
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import java.io.File
import java.net.URI
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

interface ChatImageBackend {
    suspend fun images(settings: Settings, request: ChatImageRequest, referencePaths: List<String> = emptyList()): Flow<ImageGenerationItem>
    suspend fun referencePath(url: String): String
    suspend fun saveChatImage(item: ImageGenerationItem): String
}

class ImageGenerationService(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val filesManager: FilesManager,
) : ChatImageBackend {
    override suspend fun images(
        settings: Settings,
        request: ChatImageRequest,
        referencePaths: List<String>,
    ): Flow<ImageGenerationItem> {
        val model = settings.findModelById(Uuid.parse(request.modelId))
            ?: error("请先在模型配置页选择生图模型")
        require(model.type == ModelType.IMAGE) { "请选择图片类型的生图模型" }
        val provider = model.findProviderForRequest(settings.providers) ?: error("生图模型所属供应商不存在，请重新选择模型")
        require(provider is ProviderSetting.OpenAI) { "当前图片接口仅支持 OpenAI 兼容供应商，请在模型配置页重新选择" }
        require(referencePaths.isEmpty() || model.imageEditSupported) { "所选生图模型未启用参考图修改，请更换模型或修改模型能力设置" }
        require(referencePaths.size <= 1 || model.imageMultipleReferencesSupported) { "所选生图模型只支持一张参考图，请减少参考图或更换模型" }
        val implementation = providerManager.getProviderByType(provider)
        return if (referencePaths.isEmpty()) {
            implementation.generateImage(provider, ImageGenerationParams(
                model = model, prompt = request.prompt, numOfImages = request.count, size = request.size,
                customHeaders = model.customHeaders, customBody = model.customBodies,
            ))
        } else {
            implementation.editImage(provider, ImageEditParams(
                model = model, prompt = request.prompt, images = referencePaths,
                numOfImages = request.count, size = request.size,
                customHeaders = model.customHeaders, customBody = model.customBodies,
            ))
        }
    }

    override suspend fun referencePath(url: String): String = withContext(Dispatchers.IO) {
        val uri = URI(url)
        require(uri.scheme == "file") { "参考图片需要保存在本机，请重新上传这张图片" }
        val file = File(uri).canonicalFile
        require(file.toPath().startsWith(context.filesDir.canonicalFile.toPath()) && file.isFile) {
            "参考图片已丢失，请重新上传或生成"
        }
        file.absolutePath
    }

    override suspend fun saveChatImage(item: ImageGenerationItem): String = withContext(Dispatchers.IO) {
        val mime = item.mimeType.substringBefore(';').lowercase()
        val extension = when (mime) {
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/webp" -> "webp"
            else -> error("生图服务返回了不支持的图片格式：$mime")
        }
        val bytes = Base64.Default.decode(item.data.substringAfter("base64,", item.data))
        require(bytes.isNotEmpty()) { "生图服务返回了空图片" }
        val entity = filesManager.saveManagedFromBytes(
            folder = FileFolders.UPLOAD,
            bytes = bytes,
            displayName = "image_${Uuid.random()}.$extension",
            mimeType = mime,
        )
        filesManager.getFile(entity).toUri().toString()
    }
}
