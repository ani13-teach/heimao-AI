#include <jni.h>
#include <atomic>
#include <chrono>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include "quickjs/quickjs.h"

namespace {
using Clock = std::chrono::steady_clock;
constexpr size_t MAX_OUTPUT = 256 * 1024;
constexpr size_t MAX_ARGUMENT = 256 * 1024;
constexpr int MAX_CALLS = 128;

std::string quote(const std::string &s) {
    std::string out = "\"";
    for (unsigned char c : s) {
        if (c == '"' || c == '\\') { out += '\\'; out += c; }
        else if (c < 32) {
            const char *hex = "0123456789abcdef";
            out += "\\u00"; out += hex[c >> 4]; out += hex[c & 15];
        } else out += c;
    }
    return out + '"';
}
struct Vm {
    JSRuntime *rt = nullptr;
    JSContext *ctx = nullptr;
    JSValue api = JS_UNDEFINED;
    std::atomic<bool> cancelled{false};
    Clock::time_point deadline;
    bool stopped = false;
    size_t outputBytes = 0;
    int outputs = 0;
    int calls = 0;
    std::vector<std::string> events;
    ~Vm() {
        if (ctx) { JS_FreeValue(ctx, api); JS_FreeContext(ctx); }
        if (rt) JS_FreeRuntime(rt);
    }
    void crash(const std::string &message) {
        if (stopped) return;
        stopped = true;
        events.push_back("{\"kind\":\"crash\",\"a\":" + quote(message) + "}");
    }
};
std::mutex registryMutex;
std::unordered_map<jlong, std::shared_ptr<Vm>> registry;
std::atomic<jlong> nextId{1};
std::shared_ptr<Vm> find(jlong id) {
    std::lock_guard<std::mutex> lock(registryMutex);
    auto found = registry.find(id);
    return found == registry.end() ? nullptr : found->second;
}
std::string bytes(JNIEnv *env, jbyteArray input) {
    if (!input) return {};
    auto length = env->GetArrayLength(input);
    std::string result(length, '\0');
    env->GetByteArrayRegion(input, 0, length, reinterpret_cast<jbyte *>(result.data()));
    return result;
}
jbyteArray output(JNIEnv *env, const std::string &s) {
    auto result = env->NewByteArray(static_cast<jsize>(s.size()));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    return result;
}
std::string string(JSContext *ctx, JSValueConst value) {
    size_t length = 0;
    const char *text = JS_ToCStringLen(ctx, &length, value);
    if (!text) return "JavaScript exception";
    std::string result(text, length);
    JS_FreeCString(ctx, text);
    return result;
}
int interrupted(JSContext *, void *opaque) {
    auto vm = static_cast<Vm *>(opaque);
    return vm->cancelled.load() || vm->stopped || Clock::now() >= vm->deadline;
}
void exception(Vm &vm) {
    JSValue error = JS_GetException(vm.ctx);
    std::string message = string(vm.ctx, error);
    JSValue stack = JS_GetPropertyStr(vm.ctx, error, "stack");
    if (JS_IsString(stack)) message += "\n" + string(vm.ctx, stack);
    JS_FreeValue(vm.ctx, stack);
    JS_FreeValue(vm.ctx, error);
    if (vm.cancelled.load()) message = "Execution cancelled";
    else if (Clock::now() >= vm.deadline) message = "Execution timed out";
    vm.crash(message);
}
JSValue bridge(JSContext *ctx, JSValueConst, int argc, JSValueConst *argv) {
    auto &vm = *static_cast<Vm *>(JS_GetContextOpaque(ctx));
    if (vm.stopped) return JS_UNDEFINED;
    std::string kind = argc ? string(ctx, argv[0]) : "";
    if (kind == "output") {
        vm.outputBytes += argc > 2 ? string(ctx, argv[2]).size() : 0;
        if (++vm.outputs > 1000 || vm.outputBytes > MAX_OUTPUT) {
            vm.crash("Script output exceeds 256 KiB or 1000 items; return a summary instead");
            return JS_ThrowRangeError(ctx, "Output limit exceeded");
        }
    }
    if (kind == "call" || kind == "global") {
        if (++vm.calls > MAX_CALLS || (argc > 3 && string(ctx, argv[3]).size() > MAX_ARGUMENT)) {
            vm.crash("Script exceeds 128 calls or 256 KiB per call's arguments");
            return JS_ThrowRangeError(ctx, "Tool call limit exceeded");
        }
    }
    if (kind == "done" && argc > 2 && string(ctx, argv[2]).size() > MAX_OUTPUT) {
        vm.crash("Script return value exceeds 256 KiB; return a summary instead");
        return JS_ThrowRangeError(ctx, "Return value limit exceeded");
    }
    JSValue event = JS_NewObject(ctx);
    JS_SetPropertyStr(ctx, event, "kind", JS_NewStringLen(ctx, kind.data(), kind.size()));
    const char *names[] = {"a", "b", "c"};
    for (int i = 1; i < argc && i <= 3; ++i)
        JS_SetPropertyStr(ctx, event, names[i - 1], JS_DupValue(ctx, argv[i]));
    JSValue json = JS_JSONStringify(ctx, event, JS_UNDEFINED, JS_UNDEFINED);
    if (JS_IsException(json)) exception(vm);
    else vm.events.push_back(string(ctx, json));
    JS_FreeValue(ctx, json);
    JS_FreeValue(ctx, event);
    if (kind == "done") vm.stopped = true;
    return JS_UNDEFINED;
}
void call(Vm &vm, const char *name, int count, JSValue *args) {
    JSValue fn = JS_GetPropertyStr(vm.ctx, vm.api, name);
    JSValue result = JS_Call(vm.ctx, fn, vm.api, count, args);
    JS_FreeValue(vm.ctx, fn);
    for (int i = 0; i < count; ++i) JS_FreeValue(vm.ctx, args[i]);
    if (JS_IsException(result)) exception(vm);
    JS_FreeValue(vm.ctx, result);
}
jbyteArray drain(JNIEnv *env, Vm &vm) {
    JSContext *ctx = nullptr;
    // Bound each batch so cancellation also stops an endless chain of short promise jobs.
    for (int i = 0; i < 50 && !vm.stopped && JS_IsJobPending(vm.rt); ++i) {
        if (interrupted(vm.ctx, &vm)) { vm.crash("Execution timed out or cancelled"); break; }
        if (JS_ExecutePendingJob(vm.rt, &ctx) < 0) { exception(vm); break; }
    }
    bool pending = !vm.stopped && JS_IsJobPending(vm.rt);
    if (!pending && !vm.stopped) call(vm, "stalled", 0, nullptr);
    std::string result = "{\"pending\":" + std::string(pending ? "true" : "false") + ",\"events\":[";
    for (size_t i = 0; i < vm.events.size(); ++i) { if (i) result += ','; result += vm.events[i]; }
    vm.events.clear();
    return output(env, result + "]}");
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_rerere_workspace_codemode_NativeCodemodeVm_create(JNIEnv *, jobject, jlong timeoutMs) {
    auto vm = std::make_shared<Vm>();
    vm->deadline = Clock::now() + std::chrono::milliseconds(timeoutMs);
    vm->rt = JS_NewRuntime();
    if (!vm->rt) return 0;
    JS_SetMemoryLimit(vm->rt, 32 * 1024 * 1024);
    JS_SetCanBlock(vm->rt, false);
    JS_SetMaxStackSize(vm->rt, 512 * 1024);
    JS_SetInterruptHandler(vm->rt, interrupted, vm.get());
    vm->ctx = JS_NewContext(vm->rt);
    if (!vm->ctx) return 0;
    JS_SetContextOpaque(vm->ctx, vm.get());
    jlong id = nextId++;
    std::lock_guard<std::mutex> lock(registryMutex);
    registry.emplace(id, vm);
    return id;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_workspace_codemode_NativeCodemodeVm_startNative(
        JNIEnv *env, jobject, jlong id, jbyteArray prelude, jbyteArray tools, jbyteArray globals, jbyteArray source) {
    auto vm = find(id);
    if (!vm) return output(env, "{}");
    auto p = bytes(env, prelude);
    auto code = bytes(env, source);
    JSValue factory = JS_Eval(vm->ctx, p.c_str(), p.size(), "codemode-prelude.js", JS_EVAL_TYPE_GLOBAL);
    if (JS_IsException(factory)) exception(*vm);
    else {
        auto t = bytes(env, tools), g = bytes(env, globals);
        JSValue args[] = {JS_NewCFunction(vm->ctx, bridge, "bridge", 4),
                          JS_NewStringLen(vm->ctx, t.data(), t.size()),
                          JS_NewStringLen(vm->ctx, g.data(), g.size()), JS_NewString(vm->ctx, "{}")};
        vm->api = JS_Call(vm->ctx, factory, JS_UNDEFINED, 4, args);
        for (auto arg : args) JS_FreeValue(vm->ctx, arg);
        if (JS_IsException(vm->api)) { vm->api = JS_UNDEFINED; exception(*vm); }
        if (!vm->stopped) {
            auto wrapped = "(async (tools, console) => {" + code + "\n})";
            JSValue fn = JS_Eval(vm->ctx, wrapped.c_str(), wrapped.size(), "codemode.js", JS_EVAL_TYPE_GLOBAL);
            if (JS_IsException(fn)) exception(*vm);
            else { JSValue runArgs[] = {fn}; call(*vm, "run", 1, runArgs); }
        }
    }
    JS_FreeValue(vm->ctx, factory);
    return drain(env, *vm);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_workspace_codemode_NativeCodemodeVm_deliverNative(
        JNIEnv *env, jobject, jlong id, jint callId, jboolean ok, jbyteArray payload) {
    auto vm = find(id);
    if (!vm) return output(env, "{}");
    auto p = bytes(env, payload);
    if (!vm->stopped) {
        JSValue args[] = {JS_NewInt32(vm->ctx, callId), JS_NewBool(vm->ctx, ok),
                          JS_NewStringLen(vm->ctx, p.data(), p.size())};
        call(*vm, "settle", 3, args);
    }
    return drain(env, *vm);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_workspace_codemode_NativeCodemodeVm_pumpNative(JNIEnv *env, jobject, jlong id) {
    auto vm = find(id);
    return vm ? drain(env, *vm) : output(env, "{}");
}
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_workspace_codemode_NativeCodemodeVm_interruptNative(JNIEnv *, jobject, jlong id) {
    if (auto vm = find(id)) vm->cancelled.store(true);
}
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_workspace_codemode_NativeCodemodeVm_closeNative(JNIEnv *, jobject, jlong id) {
    std::lock_guard<std::mutex> lock(registryMutex);
    registry.erase(id);
}
