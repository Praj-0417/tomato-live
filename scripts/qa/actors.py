#!/usr/bin/env python3
"""Create test actors and save ids and tokens to a temp file outside the repo.

  actors.py [--riders 2] [--restaurants 1] [--customers 1] [--near 12.9716,77.5946] [--capacity 2]
"""
import argparse, json, os, tempfile
import qalib as q

p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
p.add_argument("--riders", type=int, default=2)
p.add_argument("--restaurants", type=int, default=1)
p.add_argument("--customers", type=int, default=1)
p.add_argument("--near", default="12.9716,77.5946")
p.add_argument("--capacity", type=int, default=2)
a = p.parse_args()
data = q.actors(a.riders, a.restaurants, a.customers, tuple(map(float, a.near.split(","))), a.capacity)
fd, path = tempfile.mkstemp(prefix="tomato-qa-actors-", suffix=".json")  # mode 0600
with os.fdopen(fd, "w") as f:
    json.dump(data, f, indent=1)
print(path)
