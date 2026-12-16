#!/usr/bin/env python3
"""Prune a telegram-tt dist for local serving and copy it into velo-web/dist.

Drops sourcemaps (*.map, ~31 MiB) and the img-apple-160 emoji set
(64px set kept). Keeps LICENSE/NOTICE (GPLv3). Prints before/after sizes
and fails if an api/gramjs worker chunk is present (adapter regression:
GramJS must not be in the bundle).

Usage: python3 prune_dist.py <src_dist> <dst_dist>
"""
import os
import shutil
import sys


def tree_size(path):
    total = 0
    for root, _dirs, files in os.walk(path):
        for f in files:
            total += os.path.getsize(os.path.join(root, f))
    return total


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    src, dst = sys.argv[1], sys.argv[2]
    if not os.path.isfile(os.path.join(src, "index.html")):
        print("error: %s/index.html missing — build first" % src)
        return 1

    worker_chunks = []
    for root, _dirs, files in os.walk(src):
        for f in files:
            low = f.lower()
            if "worker" in low and ("api" in low or "gramjs" in low):
                worker_chunks.append(os.path.join(root, f))
    if worker_chunks:
        print("error: api/gramjs worker chunk present (adapter not applied?):")
        for c in worker_chunks:
            print("  " + c)
        return 1

    before = tree_size(src)
    if os.path.isdir(dst):
        shutil.rmtree(dst)

    def ignore(_dir, names):
        dropped = []
        for n in names:
            if n.endswith(".map") or n == "img-apple-160":
                dropped.append(n)
        return dropped

    shutil.copytree(src, dst, ignore=ignore)
    after = tree_size(dst)
    print("dist pruned: %.1f MiB -> %.1f MiB (%s)"
          % (before / 1048576, after / 1048576, dst))
    js = []
    for root, _dirs, files in os.walk(dst):
        for f in files:
            if f.endswith(".js"):
                js.append((os.path.getsize(os.path.join(root, f)), f))
    js.sort(reverse=True)
    print("largest JS chunks:")
    for size, name in js[:8]:
        print("  %7.1f KiB  %s" % (size / 1024, name))
    return 0


if __name__ == "__main__":
    sys.exit(main())
