#!/usr/bin/env python3
"""Sign (and optionally send) a payment webhook, over the exact bytes sent.

  sign_webhook.py ORDER_ID AMOUNT [--event-id ID] [--send]
  sign_webhook.py --body-file event.json          # sign a file byte for byte
"""
import argparse, sys
import qalib as q

p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
p.add_argument("order_id", nargs="?")
p.add_argument("amount", nargs="?", type=float)
p.add_argument("--event-id")
p.add_argument("--body-file")
p.add_argument("--timestamp", type=int)
p.add_argument("--send", action="store_true")
a = p.parse_args()
if a.body_file:
    raw = open(a.body_file, "rb").read()
elif a.order_id and a.amount is not None:
    raw = q.webhook_body(a.order_id, a.amount, a.event_id)
else:
    p.error("give ORDER_ID and AMOUNT, or --body-file")
sig = q.sign(raw, a.timestamp)
print("X-Signature:", sig)
print("Body:", raw.decode())
if a.send:
    r = q.post("/api/payments/webhook", raw=raw, headers={"X-Signature": sig})
    print("Response:", r)
    sys.exit(0 if r.status == 200 else 1)
