"""The part of an ntfy server that the players use: a message posted to a topic reaches those who read its /json just then."""
import json
import queue
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOPIC = "players"


class Handler(BaseHTTPRequestHandler):
    readers = []

    def log_message(self, *args):
        pass

    def do_GET(self):
        mine = queue.Queue()
        self.readers.append(mine)
        self.send_response(200)
        self.end_headers()
        event = {"event": "open"}
        try:
            while True:
                self.wfile.write(json.dumps(event).encode() + b"\n")
                try:
                    event = mine.get(timeout=20)
                except queue.Empty:
                    event = {"event": "keepalive"}
        except OSError:
            self.readers.remove(mine)

    def do_POST(self):
        publish(self.rfile.read(int(self.headers["Content-Length"])).decode())
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()


def publish(message):
    for r in list(Handler.readers):
        r.put({"event": "message", "message": message})


def serve():
    server = ThreadingHTTPServer(("0.0.0.0", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server.server_port
