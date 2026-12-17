"""Use Android's verified HTTPS transport for package downloads and pip requests."""
import io
import os
import sys
import urllib.request


def _android():
    return sys.platform == "android" or "ANDROID_ROOT" in os.environ


class _AndroidBody(io.RawIOBase):
    def __init__(self, connection, stream):
        self.connection = connection
        self.stream = stream

    def readable(self):
        return True

    def read(self, size=-1):
        if self.closed or self.stream is None or size == 0:
            return b""
        from java import jarray, jbyte
        if size < 0:
            chunks = []
            while True:
                chunk = self.read(64 * 1024)
                if not chunk:
                    return b"".join(chunks)
                chunks.append(chunk)
        buffer = jarray(jbyte)(min(size, 128 * 1024))
        count = self.stream.read(buffer)
        return bytes(buffer)[:count] if count > 0 else b""

    def readinto(self, buffer):
        data = self.read(len(buffer))
        buffer[:len(data)] = data
        return len(data)

    def close(self):
        if not self.closed:
            try:
                if self.stream is not None:
                    self.stream.close()
            finally:
                self.connection.disconnect()
                super().close()


class _AndroidResponse(_AndroidBody):
    def __init__(self, url, headers, timeout=45, method="GET"):
        from java import jclass
        if not url.startswith("https://"):
            raise ValueError("Python package downloads require HTTPS")
        connection = jclass("java.net.URL")(url).openConnection()
        super().__init__(connection, None)
        connection.setConnectTimeout(int(timeout * 1000))
        connection.setReadTimeout(int(timeout * 1000))
        connection.setRequestMethod(method)
        connection.setInstanceFollowRedirects(True)
        for key, value in headers.items():
            connection.setRequestProperty(str(key), str(value))
        try:
            self.status = connection.getResponseCode()
            self.url = str(connection.getURL().toString())
            if not self.url.startswith("https://"):
                raise ValueError("Python package downloads require HTTPS")
            self.reason = str(connection.getResponseMessage())
            self.headers = {}
            for entry in connection.getHeaderFields().entrySet().toArray():
                if entry.getKey() is not None:
                    self.headers[str(entry.getKey())] = ", ".join(str(value) for value in entry.getValue().toArray())
            stream = connection.getErrorStream() if self.status >= 400 else connection.getInputStream()
        except BaseException:
            connection.disconnect()
            raise
        self.stream = stream


def open_url(request, timeout=45):
    if not _android():
        return urllib.request.urlopen(request, timeout=timeout)
    response = _AndroidResponse(request.full_url, dict(request.header_items()), timeout)
    if response.status >= 400:
        response.close()
        raise OSError(f"Python package download failed: HTTP {response.status}")
    return response


def install_pip_transport():
    if not _android():
        return
    from pip._internal.network.session import PipSession
    from pip._vendor.requests.adapters import BaseAdapter
    from pip._vendor.requests.exceptions import ConnectionError
    from pip._vendor.requests.models import Response
    from pip._vendor.requests.structures import CaseInsensitiveDict
    from pip._vendor.requests.utils import get_encoding_from_headers
    from pip._vendor.urllib3.response import HTTPResponse

    class AndroidAdapter(BaseAdapter):
        def send(self, request, stream=False, timeout=None, verify=True, cert=None, proxies=None):
            if request.method not in ("GET", "HEAD"):
                raise ValueError("Package transport supports GET and HEAD only")
            try:
                seconds = max(value or 45 for value in timeout) if isinstance(timeout, tuple) else (timeout or 45)
                body = _AndroidResponse(request.url, request.headers, seconds, request.method)
                response = Response()
                response.status_code = body.status
                response.url = body.url
                response.reason = body.reason
                response.headers = CaseInsensitiveDict(body.headers)
                response.encoding = get_encoding_from_headers(response.headers)
                response.raw = HTTPResponse(body=body, headers=body.headers, status=body.status,
                                            reason=body.reason, preload_content=False, decode_content=False)
                response.request = request
                response.connection = self
                return response
            except Exception as error:
                raise ConnectionError(str(error), request=request) from error

        def close(self):
            pass

    if not getattr(PipSession, "_workspace_android_transport", False):
        original = PipSession.__init__
        def initialize(session, *args, **kwargs):
            original(session, *args, **kwargs)
            session.mount("https://", AndroidAdapter())
        PipSession.__init__ = initialize
        PipSession._workspace_android_transport = True
