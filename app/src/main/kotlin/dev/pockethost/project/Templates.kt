package dev.pockethost.project

/**
 * Built-in project templates. Each is a complete, runnable project whose only dependency is the
 * Python standard library, so it deploys offline on a fresh install.
 */
object Templates {

    data class Template(
        val id: String,
        val title: String,
        val description: String,
        /** Relative path to file content. `{{NAME}}` and `{{PORT}}` are substituted. */
        val files: Map<String, String>,
        val usesPort: Boolean,
    )

    fun all(): List<Template> = listOf(httpApi, telegramBot, worker, blank)

    fun byId(id: String): Template? = all().firstOrNull { it.id == id }

    fun render(template: Template, name: String, port: Int): Map<String, String> =
        template.files.mapValues { (_, content) ->
            content.replace("{{NAME}}", name).replace("{{PORT}}", port.toString())
        }

    private val httpApi = Template(
        id = "http-api",
        title = "HTTP API",
        description = "A JSON API with a health check and a visit counter stored in a persistent volume.",
        usesPort = true,
        files = mapOf(
            "pockethost.yaml" to """
                name: {{NAME}}
                runtime: python
                entrypoint: main.py
                ports:
                  - name: http
                    port: {{PORT}}
                volumes:
                  - name: data
                    path: data
                health:
                  type: http
                  path: /healthz
                  port: http
                  intervalSeconds: 30
                  timeoutSeconds: 5
                restart:
                  policy: on-failure
                  maxRetries: 10
                resources:
                  memoryMb: 128
            """.trimIndent() + "\n",
            "main.py" to """
                ""${'"'}A small JSON API served by PocketHost.

                PocketHost passes the port to listen on in ${'$'}PORT and a persistent directory in
                ${'$'}POCKETHOST_DATA_DIR. Anything written there survives restarts and redeploys.
                ""${'"'}
                import json
                import os
                import signal
                import threading
                from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

                PORT = int(os.environ.get("PORT", "{{PORT}}"))
                DATA_DIR = os.environ.get("POCKETHOST_DATA_DIR", "data")
                os.makedirs(DATA_DIR, exist_ok=True)
                COUNTER = os.path.join(DATA_DIR, "visits.json")
                lock = threading.Lock()


                def bump():
                    with lock:
                        try:
                            with open(COUNTER) as f:
                                visits = json.load(f).get("visits", 0)
                        except (FileNotFoundError, ValueError):
                            visits = 0
                        visits += 1
                        tmp = COUNTER + ".tmp"
                        with open(tmp, "w") as f:
                            json.dump({"visits": visits}, f)
                        os.replace(tmp, COUNTER)  # atomic: never leaves a half-written file
                        return visits


                class Handler(BaseHTTPRequestHandler):
                    def _send(self, code, payload):
                        body = json.dumps(payload).encode()
                        self.send_response(code)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)

                    def do_GET(self):
                        if self.path == "/healthz":
                            self._send(200, {"ok": True})
                        elif self.path == "/":
                            self._send(200, {"message": "Hello from PocketHost", "visits": bump()})
                        else:
                            self._send(404, {"error": "not found"})

                    def log_message(self, fmt, *args):
                        print("%s %s" % (self.address_string(), fmt % args), flush=True)


                def main():
                    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)

                    def shutdown(*_):
                        threading.Thread(target=server.shutdown, daemon=True).start()

                    signal.signal(signal.SIGTERM, shutdown)
                    print(f"Listening on http://127.0.0.1:{PORT}", flush=True)
                    server.serve_forever()
                    print("Shut down cleanly", flush=True)


                if __name__ == "__main__":
                    main()
            """.trimIndent() + "\n",
            "requirements.txt" to "# Add pure-Python dependencies here, one per line.\n",
        ),
    )

    private val telegramBot = Template(
        id = "telegram-bot",
        title = "Telegram bot",
        description = "Receives updates from PocketHost's Telegram connector and replies. The bot token never reaches this code.",
        usesPort = true,
        files = mapOf(
            "pockethost.yaml" to """
                name: {{NAME}}
                runtime: python
                entrypoint: bot.py
                ports:
                  - name: http
                    port: {{PORT}}
                health:
                  type: http
                  path: /healthz
                  port: http
                  intervalSeconds: 30
                  timeoutSeconds: 5
                restart:
                  policy: always
                  maxRetries: 20
                resources:
                  memoryMb: 96
            """.trimIndent() + "\n",
            "bot.py" to """
                ""${'"'}Telegram bot handler for PocketHost's Telegram connector.

                PocketHost long-polls the Telegram Bot API for you, stores every update durably,
                and POSTs each one here as JSON, exactly like a Telegram webhook. Reply by
                returning a Bot API method as JSON; PocketHost performs the call with your token,
                so the token is never exposed to this process.

                Deliveries are at-least-once. Each request carries an X-PocketHost-Delivery-Id
                header (the Telegram update_id) for de-duplication, and an X-PocketHost-Bot header
                naming the bot it is for. Connect several bots and they all POST here; the
                POCKETHOST_TELEGRAM_BOTS environment variable lists each bot's id, username and path.
                ""${'"'}
                import json
                import os
                import signal
                import threading
                from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

                PORT = int(os.environ.get("PORT", "{{PORT}}"))


                def handle_update(update, bot_id=None):
                    message = update.get("message") or {}
                    chat = message.get("chat") or {}
                    text = message.get("text")
                    if not chat or text is None:
                        return None
                    who = f" (via {bot_id})" if bot_id else ""
                    if text.startswith("/start"):
                        reply = "Hi! I'm running on a phone with PocketHost." + who
                    else:
                        reply = "You said: " + text + who
                    return {"method": "sendMessage", "chat_id": chat["id"], "text": reply}


                class Handler(BaseHTTPRequestHandler):
                    def _reply(self, code, body=b"", content_type="application/json"):
                        self.send_response(code)
                        self.send_header("Content-Type", content_type)
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        if body:
                            self.wfile.write(body)

                    def do_GET(self):
                        if self.path == "/healthz":
                            self._reply(200, b"ok", "text/plain")
                        else:
                            self._reply(404)

                    def do_POST(self):
                        if self.path != "/telegram":
                            self._reply(404)
                            return
                        length = int(self.headers.get("Content-Length", "0") or 0)
                        try:
                            update = json.loads(self.rfile.read(length) or b"{}")
                        except ValueError:
                            self._reply(400)
                            return
                        # When several bots are connected they all POST here; this header says which.
                        bot_id = self.headers.get("X-PocketHost-Bot")
                        print("update", update.get("update_id"), "bot", bot_id, flush=True)
                        action = handle_update(update, bot_id)
                        self._reply(200, json.dumps(action).encode() if action else b"")

                    def log_message(self, fmt, *args):
                        pass


                def main():
                    bots = json.loads(os.environ.get("POCKETHOST_TELEGRAM_BOTS", "[]"))
                    usernames = ", ".join(str(b.get("username")) for b in bots) or "none yet"
                    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
                    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=server.shutdown, daemon=True).start())
                    print(f"Bot handler on 127.0.0.1:{PORT}/telegram; bots: {usernames}", flush=True)
                    server.serve_forever()


                if __name__ == "__main__":
                    main()
            """.trimIndent() + "\n",
        ),
    )

    private val worker = Template(
        id = "worker",
        title = "Background worker",
        description = "Does a unit of work on an interval and keeps its progress in a persistent volume.",
        usesPort = false,
        files = mapOf(
            "pockethost.yaml" to """
                name: {{NAME}}
                runtime: python
                entrypoint: worker.py
                env:
                  INTERVAL_SECONDS: "30"
                volumes:
                  - name: data
                    path: data
                restart:
                  policy: on-failure
                  maxRetries: 10
                resources:
                  memoryMb: 64
            """.trimIndent() + "\n",
            "worker.py" to """
                ""${'"'}A background worker that survives restarts by checkpointing to its volume.""${'"'}
                import json
                import os
                import signal
                import time

                DATA_DIR = os.environ.get("POCKETHOST_DATA_DIR", "data")
                INTERVAL = int(os.environ.get("INTERVAL_SECONDS", "30"))
                os.makedirs(DATA_DIR, exist_ok=True)
                STATE = os.path.join(DATA_DIR, "state.json")
                running = True


                def stop(*_):
                    global running
                    running = False


                def load():
                    try:
                        with open(STATE) as f:
                            return json.load(f)
                    except (FileNotFoundError, ValueError):
                        return {"runs": 0}


                def save(state):
                    tmp = STATE + ".tmp"
                    with open(tmp, "w") as f:
                        json.dump(state, f)
                    os.replace(tmp, STATE)


                signal.signal(signal.SIGTERM, stop)
                state = load()
                print(f"Resuming after {state['runs']} completed runs", flush=True)
                while running:
                    state["runs"] += 1
                    state["last_run"] = time.time()
                    save(state)
                    print(f"Run #{state['runs']} complete", flush=True)
                    for _ in range(INTERVAL):
                        if not running:
                            break
                        time.sleep(1)
                print("Worker stopped cleanly", flush=True)
            """.trimIndent() + "\n",
        ),
    )

    private val blank = Template(
        id = "blank",
        title = "Blank project",
        description = "A minimal script and manifest to start from.",
        usesPort = false,
        files = mapOf(
            "pockethost.yaml" to """
                name: {{NAME}}
                runtime: python
                entrypoint: main.py
                restart:
                  policy: never
            """.trimIndent() + "\n",
            "main.py" to """
                import platform
                import sys

                print("Hello from PocketHost!", flush=True)
                print("Python", sys.version.split()[0], "on", platform.machine(), flush=True)
            """.trimIndent() + "\n",
        ),
    )
}
