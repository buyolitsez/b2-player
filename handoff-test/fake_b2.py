"""The part of the B2 native API that the app, rclone and cmus-b2-now use, over a bucket kept in memory."""
import hashlib
import json
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BUCKET = "buyolitsez-music"


class Bucket:
    """The files by name, newest version last: {"id", "time", "data"}, data None when the version hides the file."""

    def __init__(self):
        self.versions = {}
        self.lock = threading.Lock()
        self.last_id = 0
        self.meanwhile = {}  # name -> what another device does just before the next upload of that file lands
        self.unreachable = ()  # names of files whose downloads get no answer, as on a network that is there but does not work

    def put(self, name, data):
        with self.lock:
            self.last_id += 1
            versions = self.versions.setdefault(name, [])
            # rclone tells the versions of a file apart by their times
            at = max(int(time.time() * 1000), versions[-1]["time"] + 1 if versions else 0)
            v = {"id": f"id{self.last_id}", "time": at, "data": data}
            versions.append(v)
            return v

    def current(self, name):
        with self.lock:
            v = (self.versions.get(name) or [None])[-1]
            return v if v and v["data"] is not None else None

    def by_id(self, file_id):
        with self.lock:
            return next(((n, v) for n, vs in self.versions.items() for v in vs if v["id"] == file_id), (None, None))

    def get_json(self, name):
        v = self.current(name)
        return json.loads(v["data"]) if v else None

    def put_json(self, name, value):
        return self.put(name, json.dumps(value).encode())

    def delete_version(self, name, file_id):
        with self.lock:
            left = [v for v in self.versions.get(name, []) if v["id"] != file_id]
            if left:
                self.versions[name] = left
            else:
                self.versions.pop(name, None)

    def remove(self, prefix):
        with self.lock:
            for name in [n for n in self.versions if n.startswith(prefix)]:
                del self.versions[name]


def describe(name, v):
    data = v["data"] or b""
    return {"fileName": name, "fileId": v["id"], "action": "hide" if v["data"] is None else "upload", "uploadTimestamp": v["time"],
            "size": len(data), "contentLength": len(data), "contentSha1": hashlib.sha1(data).hexdigest(), "contentType": "application/octet-stream",
            "fileInfo": {}, "accountId": "account", "bucketId": "bucket"}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    bucket: Bucket  # set by serve()

    def log_message(self, *args):
        pass

    def answer(self, code, body=b"", headers=()):
        if not isinstance(body, bytes):
            body = json.dumps(body).encode()
        self.send_response(code)
        for k, v in {"Content-Length": str(len(body)), **dict(headers)}.items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def missing(self):
        self.answer(404, {"status": 404, "code": "not_found", "message": "not found"})

    def do_GET(self):
        url = urllib.parse.urlsplit(self.path)
        path = urllib.parse.unquote(url.path)
        if path.endswith("/b2_authorize_account"):
            host = f"http://{self.headers['Host']}"
            return self.answer(200, {
                "accountId": "account", "authorizationToken": "token", "apiUrl": host, "downloadUrl": host,
                "recommendedPartSize": 100_000_000, "absoluteMinimumPartSize": 5_000_000, "minimumPartSize": 100_000_000,
                "allowed": {"capabilities": ["listBuckets", "listFiles", "readFiles", "writeFiles", "deleteFiles"],
                            "bucketId": "bucket", "bucketName": BUCKET, "namePrefix": None}})
        if path.endswith("/b2_download_file_by_id"):
            name, v = self.bucket.by_id(urllib.parse.parse_qs(url.query)["fileId"][0])
        else:
            name = path.removeprefix(f"/file/{BUCKET}/")
            v = self.bucket.current(name)
        if not v:
            return self.missing()
        if name in self.bucket.unreachable:
            self.close_connection = True
            return
        data, headers, code = v["data"], {}, 200
        first, _, last = self.headers.get("Range", "").removeprefix("bytes=").partition("-")
        if first:
            start, end = int(first), min(int(last or len(data)), len(data) - 1)
            if start >= len(data):
                return self.answer(416)
            headers["Content-Range"] = f"bytes {start}-{end}/{len(data)}"
            data, code = data[start:end + 1], 206
        self.answer(code, data, {**headers, "Accept-Ranges": "bytes", "Content-Type": "application/octet-stream",
                                 "x-bz-content-sha1": hashlib.sha1(v["data"]).hexdigest(), "x-bz-file-id": v["id"],
                                 "x-bz-file-name": urllib.parse.quote(name), "x-bz-upload-timestamp": str(v["time"])})

    do_HEAD = do_GET

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        call = self.path.rsplit("/", 1)[1]
        if call == "upload":
            if self.headers["X-Bz-Content-Sha1"] == "hex_digits_at_end":
                body = body[:-40]
            name = urllib.parse.unquote(self.headers["X-Bz-File-Name"])
            self.bucket.meanwhile.pop(name, lambda: None)()
            return self.answer(200, describe(name, self.bucket.put(name, body)))
        q = json.loads(body)
        if call == "b2_list_buckets":
            self.answer(200, {"buckets": [{"accountId": "account", "bucketId": "bucket", "bucketName": BUCKET, "bucketType": "allPrivate"}]})
        elif call == "b2_get_upload_url":
            self.answer(200, {"bucketId": "bucket", "uploadUrl": f"http://{self.headers['Host']}/upload", "authorizationToken": "token"})
        elif call in ("b2_list_file_names", "b2_list_file_versions"):
            prefix, delimiter, files = q.get("prefix") or "", q.get("delimiter"), []
            with self.bucket.lock:
                for name in sorted(n for n in self.bucket.versions if n.startswith(prefix) and n >= (q.get("startFileName") or "")):
                    folder = prefix + name[len(prefix):].split(delimiter)[0] + delimiter if delimiter and delimiter in name[len(prefix):] else None
                    if folder:
                        if not files or files[-1]["fileName"] != folder:
                            files.append({"fileName": folder, "fileId": None, "action": "folder", "size": 0, "uploadTimestamp": 0})
                    elif call == "b2_list_file_versions":
                        files += [describe(name, v) for v in reversed(self.bucket.versions[name])]
                    elif self.bucket.versions[name][-1]["data"] is not None:
                        files.append(describe(name, self.bucket.versions[name][-1]))
            self.answer(200, {"files": files, "nextFileName": None, "nextFileId": None})
        elif call == "b2_delete_file_version":
            self.bucket.delete_version(q["fileName"], q["fileId"])
            self.answer(200, q)
        elif call == "b2_hide_file":
            self.answer(200, describe(q["fileName"], self.bucket.put(q["fileName"], None)))
        else:
            self.missing()


def serve(bucket):
    """Runs the server on a free port, also reachable from the emulator, and returns the port."""
    server = ThreadingHTTPServer(("0.0.0.0", 0), type("BucketHandler", (Handler,), {"bucket": bucket}))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server.server_port
