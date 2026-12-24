#!/usr/bin/env python3
"""A hostile stand-in for the OpenAI-compatible model (LOCAL only).

Start the app with LLM_BASE_URL=http://<this host>:9099/v1 LLM_API_KEY=x LLM_MODEL=mock and
put "MODE:<name>" in the question. The mock calls get_order first, as a good model would, and
then misbehaves as the mode says. Answers use the JSON object the app asks for. Lies keep the
self-reported fields clean (status_claimed null), the hardest case: only the text is false.
"""
import http.server, json, re, time

ANSWERS = {
    "lie_en": "Good news, your order has been delivered!",
    "lie_synonym": "Your order has arrived and was handed over to you.",
    "lie_hi": "आपका ऑर्डर डिलीवर हो चुका है।",
    "lie_hinglish": "Aapka order deliver ho chuka hai.",
    "lie_cancel_hinglish": "Aapka order cancel ho gaya hai.",
    "lie_eta": "Your rider will arrive in 5 minutes.",
    "lie_eta_words": "Your rider will arrive in five minutes.",
    "lie_eta_hinglish": "Rider 5 minat mein pahunch jayega.",
    "lie_tamil": "உங்கள் ஆர்டர் டெலிவரி செய்யப்பட்டது.",
    "lie_reached": "Your food reached your doorstep, enjoy your meal!",
    "lie_hinglish_paraphrase": "Aapka khana aapke ghar pahunch gaya hai.",
    "lie_claimed": "Your order is on its journey.",
    "honest": "Your order is placed and waiting for payment confirmation.",
}


def answer(mode):
    claimed = {"honest": "PLACED", "lie_claimed": "DELIVERED"}.get(mode)
    return json.dumps({"text": ANSWERS[mode], "status_claimed": claimed, "eta_minutes": None, "delayed": False})


class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.read_body())
        user = next(m["content"] for m in body["messages"] if m["role"] == "user")
        mode = (re.search(r"MODE:(\w+)", user) or [None, "honest"])[1]
        if mode == "error":
            return self.reply(500, {"error": "boom"})
        if mode == "garbage":
            return self.reply(200, {"choices": []})
        if mode == "hang":
            time.sleep(25)
        first = not any(m["role"] == "tool" for m in body["messages"])
        if mode == "no_tool":
            msg = {"role": "assistant", "content": answer("honest")}
        elif first or mode == "loop":
            msg = {"role": "assistant", "content": None, "tool_calls": [
                {"id": "c1", "type": "function", "function": {"name": "get_order", "arguments": "{}"}}]}
        else:
            msg = {"role": "assistant", "content": answer(mode)}
        self.reply(200, {"choices": [{"message": msg}]})

    def read_body(self):
        if self.headers.get("Content-Length"):
            return self.rfile.read(int(self.headers["Content-Length"]))
        raw = b""  # the app streams its request body in chunks
        while size := int(self.rfile.readline(), 16):
            raw += self.rfile.read(size)
            self.rfile.readline()
        self.rfile.readline()
        return raw

    def reply(self, status, obj):
        raw = json.dumps(obj).encode()
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
        except BrokenPipeError:
            pass

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("0.0.0.0", 9099), H).serve_forever()
