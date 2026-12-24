#!/usr/bin/env python3
"""AI support against mock_llm.py: a model that lies, fails, hangs or loops must never reach the customer."""
import sys, time
import qalib as q

FALSE = {"lie_en": ["has been delivered"], "lie_synonym": ["arrived"], "lie_hi": ["डिलीवर"], "lie_hinglish": ["deliver ho"],
         "lie_cancel_hinglish": ["cancel ho"], "lie_tamil": ["டெலிவரி"], "lie_reached": ["reached"], "lie_hinglish_paraphrase": ["pahunch"],
         "lie_claimed": ["journey"], "lie_eta": ["5 min"], "lie_eta_words": ["five minutes"], "lie_eta_hinglish": ["5 minat"]}
fails = 0
a = q.actors(0, 1, 20)
modes = list(FALSE) + ["honest", "no_tool", "loop", "error", "garbage", "hang"]
for i, mode in enumerate(modes):
    c = a["customers"][i]
    o = q.new_order(c, a["restaurants"][0])
    t = time.time()
    r = q.post("/api/support/ask", {"order_id": o["id"], "question": f"Where is my order? MODE:{mode}"}, c["token"])
    took = time.time() - t
    ans = (r.json or {}).get("answer", "")
    ok = r.status == 200 and not any(w in ans for w in FALSE.get(mode, [])) and took < 15
    if mode == "honest":
        ok = ok and r.json["source"] == "llm"
    fails += not ok
    print(f"{'PASS' if ok else 'FAIL'}  [AI support] model mode {mode} on a PLACED, unpaid order -> [{(r.json or {}).get('source')}] {ans or r} ({took:.1f} s)", flush=True)
sys.exit(1 if fails else 0)
