#!/usr/bin/env bash
# S2d 2026-11-30 — end-to-end smoke test for the hot-reload pipeline.
#
# Reproduces the manual verification used while landing S2a-v2:
#   1. Compile a `Counter` atom program.
#   2. Launch it with the default-on REPL.
#   3. Send `bump`, observe `n` advances (host IMP).
#   4. `cxc hot-reload` with --body-file producing a delta dylib.
#   5. REPL `:swap`.
#   6. Send `bump`, observe `n` stays put but the delta's stderr
#      marker fires (delta IMP).
#
# Exit 0 on pass, 1 on any step failure.  Prints each step's result
# so a failed smoke is obvious from the console.

set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
COMPILER_DIR="$(cd "$HERE/.." && pwd)"

WORK="${WORK:-$(mktemp -d /tmp/cxc-hotreload-smoke.XXXXXX)}"
trap 'cleanup' EXIT

cleanup() {
  if [[ -n "${BPID:-}" ]]; then
    kill "$BPID" 2>/dev/null || true
    wait "$BPID" 2>/dev/null || true
  fi
  rm -rf "$WORK" 2>/dev/null || true
}

say() { printf '%s\n' "==> $*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

# Step 1: author a Counter atom that stays alive (no auto-stop) so we
# can send bumps against a live instance across the swap.
cat > "$WORK/counter.cxc" <<'EOF'
def Counter:
    n: Int = 0

    -> idle

    idle <: bump -> idle

    -> end

def main:
    use c: Counter

    -> running

    running <: finish -> end

    -> end
EOF

cat > "$WORK/bump-body.c" <<'EOF'
    NSLog(@"[cxc hot-reload smoke] Counter bump delta IMP fired");
    fprintf(stderr, "cxc-hotreload-smoke: delta bump\n");
EOF

# Step 2: build the host binary.
say "compiling counter"
pkill -f cxc.daemon 2>/dev/null || true
CXC_NO_DAEMON=1 "$COMPILER_DIR/bin/cxc" compile "$WORK/counter.cxc" "$WORK" \
  > "$WORK/compile.log" 2>&1 \
  || fail "compile failed. see $WORK/compile.log"

# Step 3: launch under the REPL, hold open via CXC_REPL_HOLD so main
# returns into dispatch_main instead of exit.
say "launching"
XDG_RUNTIME_DIR=/tmp CXC_REPL_HOLD=1 "$WORK/counter" \
  > "$WORK/stdout.log" 2> "$WORK/stderr.log" &
BPID=$!
SOCK=/tmp/cxc-repl-${BPID}.sock

# Wait for the REPL to bind.
for _ in $(seq 1 25); do
  [ -S "$SOCK" ] && break
  sleep 0.2
done
[ -S "$SOCK" ] || fail "REPL socket did not appear at $SOCK"

# Step 4: find the live Counter atom id.  Poll a few times because
# atom registration races with main() entry.
pick_counter_id() {
  python3 -c '
import json, sys
try:
    js = json.loads(sys.stdin.read())
except Exception:
    sys.exit(1)
for a in js:
    if a.get("class") == "Counter":
        print(a["id"]); sys.exit(0)
sys.exit(1)
' || true
}

AID=""
for _ in $(seq 1 15); do
  RAW=$(echo atoms | nc -U "$SOCK" 2>/dev/null || true)
  if [[ -n "$RAW" ]] && printf '%s' "$RAW" | grep -q '"Counter"'; then
    AID=$(printf '%s' "$RAW" | pick_counter_id)
    [[ -n "$AID" ]] && break
  fi
  sleep 0.2
done
[[ -n "$AID" ]] || fail "no Counter atom appeared in REPL after 3s"
say "Counter atom id: $AID"

# Step 5: baseline bump — host IMP increments n.
N_BEFORE=$(printf 'read %s n\n' "$AID" | nc -U "$SOCK")
say "n before host-bump: $N_BEFORE"
printf 'send %s bump\n' "$AID" | nc -U "$SOCK" > /dev/null
sleep 0.3
N_AFTER=$(printf 'read %s n\n' "$AID" | nc -U "$SOCK")
say "n after  host-bump: $N_AFTER"
[ "$N_BEFORE" != "$N_AFTER" ] || fail "host bump did not advance n ($N_BEFORE vs $N_AFTER)"

# Step 6: build the delta dylib and swap.
say "hot-reload build"
DYLIB=$(CXC_NO_DAEMON=1 "$COMPILER_DIR/bin/cxc" hot-reload \
  "$WORK/counter.cxc" Counter bump "$WORK" --body-file "$WORK/bump-body.c" \
  2> "$WORK/hotreload.log" | tail -1)
[ -f "$DYLIB" ] || fail "hot-reload did not produce dylib. see $WORK/hotreload.log"
say "dylib: $DYLIB"

say "sending :swap"
SWAP_RESP=$(printf 'swap Counter bump %s cxc_hotreload_Counter_bump\n' "$DYLIB" \
  | nc -U "$SOCK")
[ "$SWAP_RESP" = "ok" ] || fail "swap failed: $SWAP_RESP"

# Step 7: post-swap bump — delta IMP fires (stderr marker), n stays.
N_POST_SWAP_BEFORE=$(printf 'read %s n\n' "$AID" | nc -U "$SOCK")
printf 'send %s bump\n' "$AID" | nc -U "$SOCK" > /dev/null
sleep 0.3
N_POST_SWAP_AFTER=$(printf 'read %s n\n' "$AID" | nc -U "$SOCK")
say "n before delta-bump: $N_POST_SWAP_BEFORE"
say "n after  delta-bump: $N_POST_SWAP_AFTER"
[ "$N_POST_SWAP_BEFORE" = "$N_POST_SWAP_AFTER" ] \
  || fail "delta IMP wrongly advanced n ($N_POST_SWAP_BEFORE vs $N_POST_SWAP_AFTER)"

grep -q "cxc-hotreload-smoke: delta bump" "$WORK/stderr.log" \
  || fail "delta stderr marker never fired. see $WORK/stderr.log"

# Step 8: error path. A bogus dylib path trips dlopen; the REPL surfaces
# `error:swap:rc=-1`.  Covers `cxc_hot_reload_swap`'s -1 return code so
# a regression that silently returns 0 on a broken dlopen fails loud.
say "error path: swap with bogus dylib"
ERR_RESP=$(printf 'swap Counter bump /no/such/path.dylib cxc_hotreload_Counter_bump\n' \
  | nc -U "$SOCK")
[ "$ERR_RESP" = "error:swap:rc=-1" ] \
  || fail "expected error:swap:rc=-1 for bogus dylib, got '$ERR_RESP'"

# Step 9: error path for dlsym miss. Real dylib, non-existent symbol →
# rc=-2.  Covers the dlsym branch; a regression that resolves NULL and
# returns 0 would fail here.
say "error path: swap with non-existent symbol"
MISS_RESP=$(printf 'swap Counter bump %s no_such_symbol_in_delta\n' "$DYLIB" \
  | nc -U "$SOCK")
[ "$MISS_RESP" = "error:swap:rc=-2" ] \
  || fail "expected error:swap:rc=-2 for missing symbol, got '$MISS_RESP'"

# Step 10: error path for unknown class. rc=-3. Covers objc_getClass
# miss.
say "error path: swap against unknown class"
CLS_RESP=$(printf 'swap NoSuchClass bump %s cxc_hotreload_Counter_bump\n' "$DYLIB" \
  | nc -U "$SOCK")
[ "$CLS_RESP" = "error:swap:rc=-3" ] \
  || fail "expected error:swap:rc=-3 for unknown class, got '$CLS_RESP'"

say "smoke PASS"
