# The driver library for a terminal demo of a pull request: a take is one recorded terminal
# session that proves one claim with real commands and their real output. A driver script sources
# this file, starts a take, types lines the way a person does, waits for text on the screen, and
# ends the take. The cast is then masked and rendered to a GIF. Nothing here publishes: bin/pr-media
# does that, and only for GIFs.
#
# Tools: tmux, asciinema 3, agg, python3, lsof. Works with the bash 3.2 of macOS, and with bash
# only: sourced from zsh it refuses, because zsh splits no words and has no ${!name}. A driver is
# a bash script, and the mask, render and frame calls go at its end or in a second bash script.
#
# How a take is recorded. The panes live in an inner tmux server on its own socket. An outer tmux
# session runs `asciinema rec` on a client attached to the inner server, so the cast holds what a
# person at that terminal sees, with one pane or two. The driver talks to the inner panes only.
#
# The caller sets, before demo_start:
#
#   DEMO_OUT       directory for every file of the take: NAME.cast, NAME.txt, NAME.rc
#   DEMO_PREFIX    prefix of the tmux session and socket names, one for each recording agent
#   DEMO_ROOT      the worktree the take runs in; the prompt shows paths below it and the mask
#                  replaces it
#
# and may set:
#
#   DEMO_ROOT_AS     what the mask writes in place of DEMO_ROOT, default ~/eezo
#   DEMO_COLS        width, default 120          DEMO_ROWS   height, default 34
#   DEMO_TYPE_DELAY  seconds between two typed characters, default 0.05
#   DEMO_RC_EXTRA    shell lines added at the end of the rc file of every pane: functions that
#                    name the two launchers of a before and after take, variables the take needs
#   DEMO_MASK        more text to mask, one `text=replacement` on each line: an account name, an
#                    organization name, a cookie value, a token
#   DEMO_AGG_OPTS    options for agg in place of the defaults, see demo_render
#
#   . bin/lib/demo.sh
#   DEMO_OUT=/some/scratch/dir DEMO_PREFIX=pr421-a DEMO_ROOT=/path/to/worktree
#   demo_start 1-routes "$DEMO_ROOT/examples/hello"
#   demo_say "$DEMO_TOP" "the routes of hello"
#   demo_type "$DEMO_TOP" "eezo routes" || demo_fail typed
#   demo_wait_new "$DEMO_TOP" 'GET +/hello' 120 || demo_fail routes
#   demo_wait_prompt "$DEMO_TOP" && sleep 2
#   demo_finish
#   demo_mask "$DEMO_OUT/1-routes.cast" && demo_render "$DEMO_OUT/1-routes.masked.cast"
#
# Every function returns 1 and says why on stderr when it cannot do its work. A wait that times
# out also prints the screen it was reading. Sleeps in a driver are the pauses the viewer gets and
# nothing else: the driver moves on when the screen says so.
#
# Two waits for text. demo_wait_new matches only what the terminal wrote after the last demo_type
# or demo_key: use it after a command, because the text of an earlier command can still be on the
# screen and the driver would type into running output. demo_wait matches the screen as it is
# now, old text included: use it for a state, and when the pattern needs ^ or $.
#
# The DEMO_ variables are plain shell variables. A second shell that masks or renders after the
# driver ended sets them again, DEMO_ROOT and DEMO_MASK above all, or the mask has nothing to
# replace but the home directory.
#
# Each pane runs `bash --noprofile --rcfile DEMO_OUT/NAME.rc`. The rc file gives a short prompt,
# the path below DEMO_ROOT, and the `port` function the viewer sees: `port 8080` prints the
# listener of the port or `8080 is free`. It unsets JAVA_TOOL_OPTIONS, because the JVM prints a
# "Picked up" line for it on every start, and sets SBT_OPTS so that sbt prints no supershell and
# no native access warnings. A take that needs one of them back sets it in DEMO_RC_EXTRA.

if [ -z "${BASH_VERSION:-}" ]; then
  echo "demo: bin/lib/demo.sh is a bash library and this shell is not bash: run the driver with bash" >&2
  return 1 2>/dev/null || exit 1
fi

_demo_err() { echo "demo: $*" >&2; }

_demo_need() {
  local v
  for v in DEMO_OUT DEMO_PREFIX DEMO_ROOT; do
    if [ -z "${!v:-}" ]; then _demo_err "$v is not set"; return 1; fi
  done
}

_demo_t() { tmux -L "$DEMO_SOCK" "$@"; }

_demo_screen() { _demo_t capture-pane -p -t "$1"; }

# Where the cast ends now: what demo_wait_new reads from.
_demo_mark() { _DEMO_MARK=$(wc -c < "$DEMO_OUT/$DEMO_NAME.cast" | tr -d ' '); }

# tmux leaves the socket file of a server that ended. It goes once no server answers on it.
_demo_drop_socket() {
  if ! _demo_t list-sessions >/dev/null 2>&1; then
    rm -f "${TMUX_TMPDIR:-/tmp}/tmux-$(id -u)/$DEMO_SOCK"
  fi
}

_demo_write_rc() {
  {
    printf '__demo_root=%q\n' "$DEMO_ROOT"
    cat <<'EOF'
unset JAVA_TOOL_OPTIONS PROMPT_COMMAND
export BASH_SILENCE_DEPRECATION_WARNING=1
export SBT_OPTS="--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow -Dsbt.supershell=false"
__demo_where() {
  case "$PWD" in
    "$__demo_root") echo eezo ;;
    "$__demo_root"/*) echo "${PWD#"$__demo_root"/}" ;;
    "$HOME") echo '~' ;;
    "$HOME"/*) echo "~/${PWD#"$HOME"/}" ;;
    *) echo "$PWD" ;;
  esac
}
PS1='\[\e[1;36m\]$(__demo_where)\[\e[0m\] $ '
port() { lsof -nP -iTCP:"$1" -sTCP:LISTEN | awk 'NR>1 {print $1,$2,$9,$10}' | grep . || echo "$1 is free"; }
EOF
    printf '%s\n' "${DEMO_RC_EXTRA:-}"
  } > "$1"
}

# demo_start NAME TOP_DIR [BOTTOM_DIR [BOTTOM_ROWS]]
# Starts the take NAME: one pane in TOP_DIR, and a second pane below it in BOTTOM_DIR when given,
# 12 rows high by default. Sets DEMO_NAME, DEMO_TOP and DEMO_BOT, empties NAME.txt, and returns
# when the recording runs and the top pane shows its prompt. A leftover session of the same name
# is ended first.
demo_start() {
  _demo_need || return 1
  if [ $# -lt 2 ]; then _demo_err "usage: demo_start NAME TOP_DIR [BOTTOM_DIR [BOTTOM_ROWS]]"; return 1; fi
  DEMO_NAME=$1
  DEMO_SESSION="$DEMO_PREFIX-$DEMO_NAME"
  DEMO_SOCK="$DEMO_PREFIX-$DEMO_NAME-in"
  DEMO_TOP=s:0.0
  DEMO_BOT=""
  local cols=${DEMO_COLS:-120} rows=${DEMO_ROWS:-34}
  local rc="$DEMO_OUT/$DEMO_NAME.rc" cast="$DEMO_OUT/$DEMO_NAME.cast" shell n
  mkdir -p "$DEMO_OUT" || return 1
  _demo_write_rc "$rc"
  : > "$DEMO_OUT/$DEMO_NAME.txt"
  rm -f "$cast"
  tmux kill-session -t "$DEMO_SESSION" 2>/dev/null
  _demo_t kill-server 2>/dev/null
  shell=$(printf 'bash --noprofile --rcfile %q' "$rc")
  _demo_t -f /dev/null new-session -d -s s -x "$cols" -y "$rows" -c "$2" "$shell" || {
    _demo_err "cannot start the inner tmux of $DEMO_NAME"; return 1; }
  _demo_t set -g status off
  _demo_t set -g pane-border-style fg=colour240
  _demo_t set -g pane-active-border-style fg=colour240
  if [ -n "${3:-}" ]; then
    _demo_t split-window -v -l "${4:-12}" -t s:0 -c "$3" "$shell" || return 1
    DEMO_BOT=s:0.1
  fi
  demo_wait_prompt "$DEMO_TOP" 20 || return 1
  tmux new-session -d -s "$DEMO_SESSION" -x "$cols" -y "$rows" \
    "$(printf 'asciinema rec --overwrite %q -c %q' "$cast" "tmux -L $DEMO_SOCK attach -t s")" || {
    _demo_err "cannot start the recording of $DEMO_NAME"; return 1; }
  tmux set -t "$DEMO_SESSION" status off
  n=0
  until [ -s "$cast" ]; do
    n=$((n + 1))
    if [ $n -ge 60 ]; then _demo_err "asciinema wrote no cast for $DEMO_NAME"; return 1; fi
    sleep 0.25
  done
  sleep 1
  _demo_mark
}

# demo_type PANE TEXT
# Types TEXT one character at a time, checks that the whole line is on the screen, then presses
# Enter. When the line did not land whole, it does not press Enter and returns 1: tmux has dropped
# characters before, and a take with a wrong command is a wrong take.
demo_type() {
  local pane=$1 text=$2 i c flat
  _demo_t select-pane -t "$pane"
  for ((i = 0; i < ${#text}; i++)); do
    c=${text:$i:1}
    # tmux reads a lone ; as its own command separator and sends nothing.
    if [ "$c" = ";" ]; then c='\;'; fi
    _demo_t send-keys -t "$pane" -l -- "$c"
    sleep "${DEMO_TYPE_DELAY:-0.05}"
  done
  sleep 0.4
  flat=$(_demo_t capture-pane -J -p -t "$pane" | tr -d '\n')
  case "$flat" in
    *"$text"*) ;;
    *) _demo_err "the typed line is not on the screen whole: $text"; _demo_screen "$pane" >&2; return 1 ;;
  esac
  _demo_mark
  _demo_t send-keys -t "$pane" Enter
}

# demo_say PANE TEXT
# Types TEXT as a shell comment, faster than a command: the caption the viewer reads in the take.
demo_say() {
  DEMO_TYPE_DELAY=${DEMO_SAY_DELAY:-0.025} demo_type "$1" "# $2" || return 1
  sleep 0.6
}

# demo_key PANE KEY...
# Presses keys by their tmux names: q, Enter, C-c, C-l, Up. For a program that reads keys. The
# viewer does not see a key press: type a caption with demo_say before it.
demo_key() {
  local pane=$1
  shift
  _demo_t select-pane -t "$pane"
  _demo_mark
  _demo_t send-keys -t "$pane" "$@"
}

# demo_wait_new PANE ERE [SECONDS]
# Waits until the terminal has written a match of the extended regular expression after the last
# demo_type or demo_key, 180 seconds by default. It reads the new part of the cast with the
# escapes removed, in any pane, so text that was on the screen before does not count. The cast
# has no dependable line ends: write the pattern without ^ and $.
demo_wait_new() {
  local n=0 max=$((${3:-180} * 4))
  until _demo_py since "$DEMO_OUT/$DEMO_NAME.cast" "${_DEMO_MARK:-0}" | grep -Eq -- "$2"; do
    n=$((n + 1))
    if [ $n -ge $max ]; then
      _demo_err "TIMEOUT after ${3:-180} s, not written in $DEMO_NAME since the last typed line: $2"
      _demo_screen "$1" >&2
      return 1
    fi
    sleep 0.25
  done
}

# demo_wait PANE ERE [SECONDS]
# Waits until a line of the pane matches the extended regular expression, 180 seconds by default.
# Text from an earlier command that is still on the screen matches at once.
demo_wait() {
  local n=0 max=$((${3:-180} * 4))
  until _demo_screen "$1" | grep -Eq -- "$2"; do
    n=$((n + 1))
    if [ $n -ge $max ]; then
      _demo_err "TIMEOUT after ${3:-180} s, not on the screen of $DEMO_NAME: $2"
      _demo_screen "$1" >&2
      return 1
    fi
    sleep 0.25
  done
}

# demo_wait_prompt PANE [SECONDS]
# Waits until the last line of the pane that is not empty is a shell prompt: the command ended.
demo_wait_prompt() {
  local n=0 max=$((${2:-180} * 4))
  sleep 0.3
  until _demo_screen "$1" | grep -v '^$' | tail -1 | grep -Eq '\$ ?$'; do
    n=$((n + 1))
    if [ $n -ge $max ]; then
      _demo_err "TIMEOUT after ${2:-180} s, no prompt on the screen of $DEMO_NAME"
      _demo_screen "$1" >&2
      return 1
    fi
    sleep 0.25
  done
}

# demo_port_pid PORT
# Prints the pid that listens on the port, or nothing. A driver keeps the pids of what it started
# and stops only those.
demo_port_pid() { lsof -t -nP -iTCP:"$1" -sTCP:LISTEN 2>/dev/null | head -1; }

# demo_wait_port PORT up|down [SECONDS]
# Waits until the port has a listener, or has none, 120 seconds by default.
demo_wait_port() {
  local n=0 max=$((${3:-120} * 4)) pid
  while :; do
    pid=$(demo_port_pid "$1")
    if [ "$2" = up ] && [ -n "$pid" ]; then return 0; fi
    if [ "$2" = down ] && [ -z "$pid" ]; then return 0; fi
    n=$((n + 1))
    if [ $n -ge $max ]; then _demo_err "TIMEOUT after ${3:-120} s, port $1 is not $2"; return 1; fi
    sleep 0.25
  done
}

# demo_ports PORT...
# Prints one line for each port, free or still listening with the pid: the final state a report
# quotes. Returns 1 when a port still listens.
demo_ports() {
  local p pid status=0
  for p in "$@"; do
    pid=$(demo_port_pid "$p")
    if [ -n "$pid" ]; then echo "port $p STILL LISTENING, pid $pid"; status=1; else echo "port $p free"; fi
  done
  return $status
}

# demo_snap LABEL
# Appends the text of each pane, with its scrollback, to DEMO_OUT/NAME.txt under the label. The
# saved text is the evidence a report quotes, since a GIF cannot be read back. The scrollback
# holds what a `clear` or C-l removed from the screen, so a snap shows more than the viewer saw
# at that moment. The file holds real paths: it is not masked and stays in DEMO_OUT.
demo_snap() {
  {
    echo "=== $1 ==="
    echo "--- top ---"
    _demo_t capture-pane -p -S -500 -t "$DEMO_TOP"
    if [ -n "$DEMO_BOT" ]; then
      echo "--- bottom ---"
      _demo_t capture-pane -p -S -500 -t "$DEMO_BOT"
    fi
  } >> "$DEMO_OUT/$DEMO_NAME.txt"
}

# demo_finish [SECONDS]
# Holds the last screen for SECONDS, 2 by default, saves it under the label end, ends the panes
# and waits until asciinema has closed the cast. tmux writes its own last screen, "[server
# exited]", when the panes end: those events are cut from the cast, so the take ends on the last
# real screen with its hold. Returns 1 when there is no cast.
demo_finish() {
  local n=0
  sleep "${1:-2}"
  demo_snap end
  _demo_t kill-server 2>/dev/null
  while tmux has-session -t "$DEMO_SESSION" 2>/dev/null; do
    n=$((n + 1))
    if [ $n -ge 60 ]; then
      _demo_err "asciinema did not end by itself in $DEMO_NAME, the session is ended now"
      tmux kill-session -t "$DEMO_SESSION" 2>/dev/null
      break
    fi
    sleep 0.25
  done
  _demo_drop_socket
  if [ ! -s "$DEMO_OUT/$DEMO_NAME.cast" ]; then _demo_err "no cast for $DEMO_NAME"; return 1; fi
  _demo_py trim "$DEMO_OUT/$DEMO_NAME.cast" || return 1
  ls -l "$DEMO_OUT/$DEMO_NAME.cast"
}

# demo_fail LABEL
# For `|| demo_fail LABEL` after a step: saves the screen, ends the take and exits 1. An EXIT trap
# of the driver still runs, which is where a temporary edit is restored and an own pid is stopped.
demo_fail() {
  _demo_err "FAILED at: $1"
  demo_snap "fail-$1"
  demo_finish 1
  exit 1
}

_DEMO_PY='
import json, os, re, sys

ESC = r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[@-Z\\^_=>]"
GAP = r"(?:\x1b\[[0-9;?]*[A-Za-z]|\r|\n)*"

def load(path):
    lines = open(path, encoding="utf-8").read().split("\n")
    return lines[0], [json.loads(l) for l in lines[1:] if l.strip() and not l.startswith("#")]

def dump(path, head, events):
    with open(path, "w", encoding="utf-8") as f:
        f.write(head + "\n")
        for e in events:
            f.write(json.dumps(e, ensure_ascii=False) + "\n")

def plain(events):
    joined = "".join(e[2] for e in events if isinstance(e[2], str))
    return re.sub(ESC + r"|\r|\n", "", joined)

def pairs():
    out = []
    for line in os.environ.get("DEMO_MASK", "").split("\n"):
        if "=" in line:
            a, b = line.split("=", 1)
            if a:
                out.append((a, b))
    root = os.environ.get("DEMO_ROOT", "")
    if root:
        out.append((root.rstrip("/"), os.environ.get("DEMO_ROOT_AS") or "~/eezo"))
    out.append((os.path.expanduser("~"), "~"))
    return out

def leaks(head, events):
    text = head + plain(events)
    home = os.path.expanduser("~").strip("/")
    found = [home] if home in text else []
    found += [a for a, _ in pairs()[:-1] if a in text and a not in found]
    return found

def mask(src, dst):
    head, events = load(src)
    rules = pairs()
    v3 = json.loads(head).get("version") == 3
    out = []
    for e in events:
        prev = out[-1] if out else None
        if prev and e[1] == "o" and prev[1] == "o" and any(
            prev[2].endswith(a[:k]) for a, _ in rules for k in range(1, len(a))
        ):
            # A masked text cut by the end of an event: the two events become one, at the time
            # of the second. Version 3 times are intervals, version 2 times are absolute.
            prev[2] += e[2]
            prev[0] = round(prev[0] + e[0], 6) if v3 else e[0]
            continue
        out.append(e)
    for a, b in rules:
        head = head.replace(a, b)
        # The text may be cut by a line wrap or a cursor move of tmux: the cut goes after it.
        cut = re.compile(GAP.join(re.escape(c) for c in a))
        gap = re.compile(GAP[:-1])
        for e in out:
            if isinstance(e[2], str):
                e[2] = cut.sub(lambda m: b + "".join(gap.findall(m.group(0))), e[2])
    found = leaks(head, out)
    if found:
        sys.exit("demo: NOT MASKED, no file written, still in %s: %s" % (src, ", ".join(found)))
    dump(dst, head, out)
    user = os.path.basename(os.path.expanduser("~"))
    n = plain(out).count(user)
    if n:
        print("demo: the word %s is still %d times in %s, look at each one" % (user, n, dst), file=sys.stderr)
    print(dst)

def check(src):
    head, events = load(src)
    found = leaks(head, events)
    if found:
        sys.exit("demo: %s is not masked, it holds: %s" % (src, ", ".join(found)))

def text(src):
    _, events = load(src)
    joined = "".join(e[2] for e in events if e[1] == "o")
    sys.stdout.write(re.sub(ESC + r"|\r", "", joined))

def frame(src, needle, which, dst):
    head, events = load(src)
    outs = [e[2] for e in events if e[1] == "o"]
    keep = len(outs)
    if needle:
        joined = "".join(outs)
        found = [m.start() for m in re.finditer(re.escape(needle), joined)]
        if not found:
            sys.exit("demo: not in the output of %s: %s" % (src, needle))
        n = {"first": 1, "last": len(found)}.get(which) or int(which)
        if n > len(found):
            sys.exit("demo: written %d times in %s, not %d: %s" % (len(found), src, n, needle))
        size = 0
        for i, o in enumerate(outs):
            size += len(o)
            if size >= found[n - 1] + len(needle):
                keep = i + 4
                break
    dump(dst, head, [[0.0, "o", "".join(outs[:keep])]])

def trim(src):
    head, events = load(src)
    for i in range(max(0, len(events) - 6), len(events)):
        e = events[i]
        if e[1] == "o" and "\x1b[?1049l" in e[2]:
            # The event keeps its time, which is the hold on the last real screen.
            dump(src, head, events[:i] + [[e[0], "o", "\x1b[m"]])
            return
    print("demo: no end screen of tmux found in %s, the cast stays as it is" % src, file=sys.stderr)

def since(src, offset):
    with open(src, "rb") as f:
        f.seek(int(offset))
        data = f.read().decode("utf-8", "ignore")
    out = []
    for line in data.split("\n")[:-1]:
        try:
            e = json.loads(line)
        except ValueError:
            continue
        if isinstance(e, list) and e[1] == "o":
            out.append(e[2])
    sys.stdout.write(re.sub(ESC + r"|\r", "", "".join(out)) + "\n")

mode = sys.argv[1]
{"mask": mask, "check": check, "text": text, "frame": frame, "trim": trim, "since": since}[mode](
    *sys.argv[2:]
)
'

_demo_py() {
  DEMO_ROOT="${DEMO_ROOT:-}" DEMO_ROOT_AS="${DEMO_ROOT_AS:-}" DEMO_MASK="${DEMO_MASK:-}" \
    python3 -I -c "$_DEMO_PY" "$@"
}

# demo_mask CAST [MASKED]
# Writes a copy of the cast, X.masked.cast by default, where DEMO_ROOT reads as DEMO_ROOT_AS, the
# home directory as ~, and each text of DEMO_MASK as its replacement. A text cut by the end of an
# event, a line wrap or a cursor move is found too. It then reads the result with the terminal
# escapes removed: when Users/<name> or a DEMO_MASK text is still there, it writes no file and
# returns 1. It warns when the bare user name is left, because that can be legitimate output.
demo_mask() {
  if [ $# -lt 1 ]; then _demo_err "usage: demo_mask CAST [MASKED]"; return 1; fi
  _demo_py mask "$1" "${2:-${1%.cast}.masked.cast}"
}

# demo_cast_text CAST
# Prints the output of the cast with the terminal escapes removed, for grep: the cast itself is
# JSON with escapes between the words. A program that redraws its screen prints a text many times.
demo_cast_text() { _demo_py text "$1"; }

# demo_render CAST [GIF] [AGG_OPTION...]
# Renders a masked cast with agg, to X.gif for X.masked.cast by default. It refuses a cast that
# still holds the home directory or a DEMO_MASK text. The defaults are `--idle-time-limit 2
# --font-size 14`; DEMO_AGG_OPTS replaces them, and an option given here wins over both. A long
# take stays small with `--fps-cap 5 --speed 1.5 --font-size 12`.
demo_render() {
  if [ $# -lt 1 ]; then _demo_err "usage: demo_render CAST [GIF] [AGG_OPTION...]"; return 1; fi
  local cast=$1 gif opts=() given skip=0 word
  shift
  case "${1:-}" in
    "" | --*) gif=${cast%.cast}; gif=${gif%.masked}.gif ;;
    *) gif=$1; shift ;;
  esac
  _demo_py check "$cast" || return 1
  given=" $* "
  # A default goes when the caller gives the same option: agg refuses an option given twice.
  for word in ${DEMO_AGG_OPTS:---idle-time-limit 2 --font-size 14}; do
    case "$word" in
      --*)
        skip=0
        case "$given" in *" $word "*) skip=1 ;; esac ;;
    esac
    if [ $skip -eq 0 ]; then opts+=("$word"); fi
  done
  agg -q ${opts[@]+"${opts[@]}"} "$@" "$cast" "$gif" || return 1
  ls -l "$gif"
}

# demo_frame CAST TEXT [WHICH] [GIF]
# Renders one still picture of the take: the screen just after TEXT was written. The Read tool
# shows the first frame of a GIF only, so this is how a moment in the middle of a take is looked
# at. WHICH is first, last or a number, and last by default: a program that redraws its screen
# writes a text many times. An empty TEXT gives the last screen of the take. TEXT is matched in
# the raw output, so use one word or a short run that the program writes in one piece. The
# picture is X.frame.gif by default and is not for publishing.
demo_frame() {
  if [ $# -lt 2 ]; then _demo_err "usage: demo_frame CAST TEXT [WHICH] [GIF]"; return 1; fi
  local cast=$1 text=$2 which=last gif one
  shift 2
  case "${1:-}" in
    first | last | [0-9]*) which=$1; shift ;;
  esac
  gif=${1:-${cast%.cast}.frame.gif}
  one=$(mktemp "${TMPDIR:-/tmp}/demo-frame.XXXXXX") || return 1
  if _demo_py frame "$cast" "$text" "$which" "$one" && agg -q --font-size 14 "$one" "$gif"; then
    rm -f "$one"
    echo "$gif"
  else
    rm -f "$one"
    return 1
  fi
}
