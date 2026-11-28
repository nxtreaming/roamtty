#!/bin/sh
# Roamtty: records what an AI coding agent is doing as options of its tmux session, which the app reads.
# Usage: agent-hook.sh <agent> <event> [tmux session], with the agent's hook JSON on stdin. Never fails the agent.
# Claude Code and Codex pass the JSON keys this reads in snake_case, Grok and Antigravity in camelCase.
PATH="$PATH:/opt/homebrew/bin:/usr/local/bin:/opt/local/bin:/home/linuxbrew/.linuxbrew/bin:/snap/bin"
agent=$1
event=$2
session=$3
# Grok and Antigravity hooks are global: only an agent the app started (through ~/.roamtty/<agent>) reports,
# except Antigravity's statusLine command which only runs when explicitly pointed at agent-hook.sh.
# Codex hooks run either inside a pane (requires ROAMTTY_AGENT=codex) or inside the shared codex app-server daemon
# (TMUX_PANE unset, matched back to a Roamtty-launched Codex pane by session_id or canonical cwd below).
case "$agent:$event" in
  agy:statusline) ;;
  grok:*|agy:*) [ "$ROAMTTY_AGENT" = "$agent" ] || exit 0 ;;
esac
# A Claude Code session sent to the background (/bg, or the agents view) runs on outside tmux. Its hooks report to the
# tmux session named in its settings; with older settings, to the pane whose recorded session it resumes.
# Codex hooks fired by the shared app-server daemon also run outside tmux and match their pane by session_id / cwd.
# statusLine hooks also cache live quotas even if started outside tmux.
[ -n "$TMUX_PANE" ] || [ "$agent" = claude ] || [ "$agent" = codex ] || [ "$event" = statusline ] || exit 0
in_pane=${TMUX_PANE:+1}
input=$(cat 2>/dev/null)
# Claude Code statusLine hook receives official 5h/7d rate_limits JSON; cache for Roamtty and forward user statusLine if set.
if [ "$agent" = claude ] && [ "$event" = statusline ]; then
  if command -v python3 >/dev/null 2>&1; then
    user_cmd=$(printf '%s' "$input" | python3 -c '
import json, os, sys, time
try:
    data = json.loads(sys.stdin.read() or "{}")
except Exception:
    data = {}
rl = data.get("rate_limits") if isinstance(data, dict) else None
if isinstance(rl, dict):
    out = {"updated_at": int(time.time())}
    for k in ("five_hour", "seven_day"):
        w = rl.get(k)
        if isinstance(w, dict) and w.get("used_percentage") is not None:
            out[k] = {"used_percentage": float(w["used_percentage"]), "resets_at": w.get("resets_at")}
    if "five_hour" in out or "seven_day" in out:
        d = os.path.expanduser("~/.roamtty")
        os.makedirs(d, exist_ok=True)
        tmp = os.path.join(d, f".quota-claude.{os.getpid()}.tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(out, f)
        os.replace(tmp, os.path.join(d, "quota-claude.json"))
try:
    cfg = json.load(open(os.path.expanduser("~/.claude/settings.json"), encoding="utf-8"))
    sl = cfg.get("statusLine") if isinstance(cfg, dict) else None
    cmd = sl.get("command", "") if isinstance(sl, dict) else ""
    if isinstance(cmd, str) and cmd.strip() and "agent-hook.sh" not in cmd:
        print(cmd)
except Exception:
    pass
' 2>/dev/null)
    if [ -n "$user_cmd" ]; then
      printf '%s' "$input" | sh -c "$user_cmd" 2>/dev/null || true
    fi
  fi
  exit 0
fi
# Antigravity CLI's official statusLine hook receives live 5h/weekly quota JSON from the running session;
# cache atomically (passively, without spawning extra CLI processes) and forward any user statusLine command.
if [ "$agent" = agy ] && [ "$event" = statusline ]; then
  if command -v python3 >/dev/null 2>&1; then
    user_cmd=$(printf '%s' "$input" | python3 -c '
import json, os, subprocess, sys, time
try:
    data = json.loads(sys.stdin.read() or "{}")
except Exception:
    data = {}
# Keep Roamtty-managed tmux pane bound to the live conversation (handles fresh start, /clear, /new, /resume)
# and reconcile stale working/waiting state when agy returns to idle/error (e.g. Esc cancel skipping Stop)
# or toggles tool confirmation dialogs.
pane = os.environ.get("TMUX_PANE") or ""
if pane and os.environ.get("ROAMTTY_AGENT") == "agy" and isinstance(data, dict):
    def tmux_get(opt):
        return subprocess.run(
            ["tmux", "show-options", "-qv", "-t", pane, opt],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=1,
        ).stdout.decode("utf-8", "replace").strip()

    def tmux_set(opt, val):
        subprocess.run(
            ["tmux", "set-option", "-q", "-t", pane, opt, val],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=1,
        )

    def tmux_unset(opt):
        subprocess.run(
            ["tmux", "set-option", "-u", "-q", "-t", pane, opt],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=1,
        )

    if "conversation_id" in data:
        cid = data.get("conversation_id") if isinstance(data.get("conversation_id"), str) else ""
        tpath = data.get("transcript_path") if isinstance(data.get("transcript_path"), str) else ""
        try:
            cur_cid = tmux_get("@roamtty_session")
            cur_tp = tmux_get("@roamtty_transcript")
            if cid:
                if cur_cid != cid:
                    tmux_set("@roamtty_session", cid)
                if tpath:
                    if cur_tp != tpath:
                        tmux_set("@roamtty_transcript", tpath)
                elif cur_cid != cid and cur_tp:
                    tmux_unset("@roamtty_transcript")
            else:
                if cur_cid:
                    tmux_unset("@roamtty_session")
                if cur_tp:
                    tmux_unset("@roamtty_transcript")
        except Exception:
            pass

    if "agent_state" in data or "tool_confirmation_pending" in data:
        try:
            cur_agent = tmux_get("@roamtty_agent")
            parts = cur_agent.split("|", 4)
            if len(parts) >= 3 and parts[2] == "agy":
                cur_state = parts[0]
                cur_tool = parts[3] if len(parts) > 3 else ""
                cur_detail = parts[4] if len(parts) > 4 else ""
                astate = data.get("agent_state") if isinstance(data.get("agent_state"), str) else ""
                confirm_pending = data.get("tool_confirmation_pending") is True
                task_count = data.get("task_count")
                if isinstance(task_count, bool) or not isinstance(task_count, int):
                    task_count = 0
                pending_inputs = data.get("pending_input_count")
                if isinstance(pending_inputs, bool) or not isinstance(pending_inputs, int):
                    pending_inputs = 0
                subagents = data.get("subagents") if isinstance(data.get("subagents"), list) else []
                has_running_subagent = any(isinstance(s, dict) and s.get("status") == "running" for s in subagents)
                has_bg = task_count > 0 or has_running_subagent
                now_ts = int(time.time())
                if confirm_pending:
                    if cur_state == "working":
                        tmux_set("@roamtty_agent", f"waiting|{now_ts}|agy|{cur_tool}|{cur_detail}")
                elif astate in ("idle", "error") and not has_bg and pending_inputs <= 0:
                    if cur_state in ("working", "waiting"):
                        turn = tmux_get("@roamtty_turn")
                        if turn.isdigit():
                            tmux_set("@roamtty_worked", str(max(0, now_ts - int(turn))))
                        tmux_set("@roamtty_agent", f"idle|{now_ts}|agy||")
                elif astate in ("working", "thinking", "tool_use"):
                    if cur_state == "waiting" and cur_tool != "ask_question":
                        tmux_set("@roamtty_agent", f"working|{now_ts}|agy|{cur_tool}|{cur_detail}")
        except Exception:
            pass
quota = data.get("quota") if isinstance(data, dict) else None
if isinstance(quota, dict):
    cleaned = {}
    for k, v in quota.items():
        if isinstance(v, dict) and v.get("remaining_fraction") is not None:
            cleaned[k] = {
                "remaining_fraction": float(v["remaining_fraction"]),
                "reset_time": v.get("reset_time"),
                "reset_in_seconds": v.get("reset_in_seconds"),
            }
    if cleaned:
        now = int(time.time())
        d = os.path.expanduser("~/.roamtty")
        os.makedirs(d, exist_ok=True)
        cache_path = os.path.join(d, "quota-agy.json")
        seen_path = os.path.join(d, "quota-agy-seen.json")
        conv_id = data.get("conversation_id")
        pane_id = os.environ.get("TMUX_PANE")
        if isinstance(conv_id, str) and conv_id:
            caller = "conv:" + conv_id
        elif pane_id:
            caller = "pane:" + pane_id
        else:
            caller = "pid:" + sys.argv[1]
        sig = {k: [round(v["remaining_fraction"], 6), v.get("reset_time") or ""] for k, v in sorted(cleaned.items())}
        seen = {}
        try:
            raw_seen = json.load(open(seen_path, encoding="utf-8"))
            if isinstance(raw_seen, dict):
                seen = raw_seen
        except Exception:
            seen = {}
        prev_entry = seen.get(caller)
        prev_sig = prev_entry.get("sig") if isinstance(prev_entry, dict) else None

        def extract_existing_buckets(obj):
            out_b = {}
            if not isinstance(obj, dict):
                return out_b
            qmap = obj.get("quota")
            if isinstance(qmap, dict):
                for bk, bv in qmap.items():
                    if isinstance(bv, dict) and bv.get("remaining_fraction") is not None:
                        out_b[bk] = (float(bv["remaining_fraction"]), bv.get("reset_time") or "")
            groups = ((obj.get("command") or {}).get("data") or {}).get("groups")
            if isinstance(groups, list):
                for g in groups:
                    if not isinstance(g, dict):
                        continue
                    gname = (g.get("name") or "").lower()
                    prefix = "3p-" if ("claude" in gname or "gpt" in gname) else ("gemini-" if "gemini" in gname else "")
                    for bv in g.get("buckets") or []:
                        if not isinstance(bv, dict) or bv.get("remaining_fraction") is None:
                            continue
                        bwin = bv.get("window")
                        bid = bv.get("id") or ((prefix + bwin) if (prefix and isinstance(bwin, str) and bwin) else "")
                        if bid:
                            out_b[bid] = (float(bv["remaining_fraction"]), bv.get("reset_time") or "")
            return out_b

        existing = None
        if os.path.isfile(cache_path):
            try:
                existing = json.load(open(cache_path, encoding="utf-8"))
            except Exception:
                existing = None

        def is_valid_reset(ts_str):
            return isinstance(ts_str, str) and len(ts_str) >= 10 and ts_str > "1970-01-02"

        now_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now))

        should_write = True
        if existing is not None:
            if prev_sig is not None and prev_sig == sig:
                # Idle session TUI redraw re-emits unchanged in-memory quota; do not clobber fresher readings.
                should_write = False
            else:
                ex_ts = int(existing.get("_fetched_at") or 0) if isinstance(existing, dict) else 0
                if ex_ts == 0 or now - ex_ts < 7 * 86400:
                    ex_buckets = extract_existing_buckets(existing)
                    same_window = False
                    newer_reset = False
                    older_reset = False
                    more_consumed = False
                    less_consumed = False
                    for bk, (nfrac, nreset) in ((k, (v["remaining_fraction"], v.get("reset_time") or "")) for k, v in cleaned.items()):
                        if bk not in ex_buckets:
                            continue
                        efrac, ereset = ex_buckets[bk]
                        n_valid = is_valid_reset(nreset)
                        e_valid = is_valid_reset(ereset)
                        if n_valid and e_valid:
                            if nreset != ereset:
                                if nreset > ereset:
                                    newer_reset = True
                                else:
                                    older_reset = True
                            else:
                                same_window = True
                                if nfrac < efrac - 1e-6:
                                    more_consumed = True
                                elif nfrac > efrac + 1e-6:
                                    less_consumed = True
                        elif not n_valid and e_valid:
                            # Untouched 100% bucket (1970-01-01): newer only if the previous window already expired.
                            if ereset < now_iso:
                                newer_reset = True
                            elif efrac < 1.0 - 1e-6:
                                older_reset = True
                        elif n_valid and not e_valid:
                            if nreset >= now_iso:
                                newer_reset = True
                    if older_reset and not newer_reset:
                        should_write = False
                    elif prev_sig is None and same_window and not newer_reset and not more_consumed and less_consumed:
                        should_write = False

        seen[caller] = {"ts": now, "sig": sig}
        if len(seen) > 32:
            keep = sorted(seen.items(), key=lambda kv: (kv[1].get("ts", 0) if isinstance(kv[1], dict) else 0), reverse=True)[:32]
            seen = dict(keep)
        try:
            stmp = os.path.join(d, f".quota-agy-seen.{os.getpid()}.tmp")
            with open(stmp, "w", encoding="utf-8") as f:
                json.dump(seen, f)
            os.replace(stmp, seen_path)
        except Exception:
            pass

        if should_write:
            model_info = data.get("model") if isinstance(data.get("model"), dict) else {}
            out = {
                "_fetched_at": now,
                "_source": "statusline",
                "model": model_info.get("id") or "",
                "quota": cleaned,
            }
            tmp = os.path.join(d, f".quota-agy.{os.getpid()}.tmp")
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(out, f)
            os.replace(tmp, cache_path)
try:
    cfg = json.load(open(os.path.expanduser("~/.gemini/antigravity-cli/settings.json"), encoding="utf-8"))
    sl = cfg.get("statusLine") if isinstance(cfg, dict) else None
    if isinstance(sl, dict) and sl.get("enabled", True) is not False:
        cmd = sl.get("command", "")
        if isinstance(cmd, str) and cmd.strip() and "agent-hook.sh" not in cmd:
            print(cmd)
except Exception:
    pass
' "$PPID" 2>/dev/null)
    if [ -n "$user_cmd" ]; then
      printf '%s' "$input" | sh -c "$user_cmd" 2>/dev/null || true
    fi
  fi
  exit 0
fi
# A Grok subagent's events are not its session's.
case "$agent:$input" in grok:*'"subagentType"'*) exit 0 ;; esac

# The string value of a JSON key (or of one of "a|b"), cleaned for one line: escapes undone, "|" and control characters gone, shortened.
field() {
  printf '%s' "$input" | sed -nE "s/(^|.*[^\\\\])\"($1)\"[[:space:]]*:[[:space:]]*\"(([^\"\\\\]|\\\\.)*)\".*/\3/p" | head -n 1 |
    sed -E 's/\\[nrt]/ /g; s/\\u[0-9a-fA-F]{4}//g; s/\\(["\\/])/\1/g' | tr '|' '/' | tr -d '\000-\037' | cut -c1-"${2:-160}"
}

# Antigravity nests the tool name at top-level toolCall.name regardless of property order; ignore "name" inside args or siblings.
agy_tool_name() {
  printf '%s' "$input" | awk '
    BEGIN { depth = 0; tc = 0; in_str = 0; tok = ""; want = ""; cap = 0 }
    {
      n = split($0, p, "\"")
      for (k = 1; k <= n; k++) {
        seg = p[k]
        if (in_str) {
          if (cap && length(str) < 80) str = str substr(seg, 1, 80)
          if (k < n) {
            bs = 0; len = length(seg)
            if (len > 0 && substr(seg, len, 1) == "\\") {
              for (j = len; j >= 1 && substr(seg, j, 1) == "\\"; j--) bs++
            }
            if (bs % 2 == 1) {
              if (cap && length(str) < 80) str = str "\""
            } else {
              in_str = 0
              if (want == "name") { print str; exit }
              tok = cap ? str : ""
              want = ""
            }
          }
        } else {
          gsub(/[ \t\r\n]+/, "", seg)
          m = length(seg)
          for (i = 1; i <= m; i++) {
            c = substr(seg, i, 1)
            if (c == ":") {
              if (tc == 0 && depth == 1 && tok == "toolCall") want = "tc"
              else if (tc > 0 && depth == tc && tok == "name") want = "name"
              else want = ""
              tok = ""
            } else if (c == "{") {
              depth++
              if (want == "tc") tc = depth
              want = ""; tok = ""
            } else if (c == "}") {
              if (tc > 0 && depth == tc) exit
              depth--; want = ""; tok = ""
            } else {
              want = ""; tok = ""
            }
          }
          if (k < n) {
            in_str = 1; str = ""
            cap = (want == "name" || (tc == 0 && depth == 1) || (tc > 0 && depth == tc))
          }
        }
      }
    }
  ' | head -n 1 | sed -E 's/\\[nrt]/ /g; s/\\u[0-9a-fA-F]{4}//g; s/\\(["\\/])/\1/g' | tr '|' '/' | tr -d '\000-\037' | cut -c1-40
}

get() { tmux show-options -qv -t "$TMUX_PANE" "$1" 2>/dev/null; }
put() { tmux set-option -q -t "$TMUX_PANE" "$1" "$2" 2>/dev/null; }

# Codex hooks fired by the shared `codex app-server` daemon inherit whatever TMUX_PANE started the daemon
# (often dead or belonging to another pane). Ignore TMUX_PANE when running under app-server or when the pane is gone.
if [ "$agent" = codex ] && [ -n "$in_pane" ] && [ -n "$input" ]; then
  _codex_pid=$PPID
  for _ in 1 2 3 4 5; do
    [ -n "$_codex_pid" ] && [ "$_codex_pid" -gt 1 ] 2>/dev/null || break
    case "$(ps -ww -o args= -p "$_codex_pid" 2>/dev/null)" in
      *app-server*) in_pane=; break ;;
    esac
    _codex_pid=$(ps -o ppid= -p "$_codex_pid" 2>/dev/null | tr -d ' ')
  done
  if [ -n "$in_pane" ] && ! tmux display-message -p -t "$TMUX_PANE" '#{pane_id}' >/dev/null 2>&1; then
    in_pane=
  fi
fi

if [ -z "$in_pane" ] && [ -n "$session" ]; then
  tmux has-session -t "=$session" 2>/dev/null || exit 0
  TMUX_PANE="=$session:"
elif [ -n "$in_pane" ]; then
  # Kept past the session's end: a background session that resumed it still reports by it.
  prev_sid=$(get @roamtty_session)
  sid=$(field 'session_id|sessionId|conversationId' 64)
  if [ "$agent" = claude ]; then put @roamtty_session "$sid"
  elif [ -n "$sid" ]; then put @roamtty_session "$sid"; fi
  tpath=$(field 'transcript_path|transcriptPath' 400)
  if [ -n "$tpath" ]; then put @roamtty_transcript "$tpath"
  elif [ -n "$sid" ] && [ "$sid" != "$prev_sid" ]; then tmux set-option -u -q -t "$TMUX_PANE" @roamtty_transcript 2>/dev/null; fi
elif [ "$agent" = codex ]; then
  # Codex hooks executed by the shared app-server daemon have no TMUX_PANE; match back to the owning Roamtty Codex pane
  # by @roamtty_session first, else bind an unbound Codex pane in the same canonical directory. Ignore daemon SessionEnd
  # (the in-pane launcher's end hook cleans up when Codex actually exits, so /new or thread GC cannot clear an active pane).
  [ "$event" != end ] || exit 0
  sid=$(field 'session_id|sessionId' 64)
  [ -n "$sid" ] || exit 0
  tpath=$(field 'transcript_path|transcriptPath' 400)
  hook_cwd=$(field 'cwd' 400)
  TMUX_PANE=$(tmux list-panes -a -F '#{pane_id}	#{@roamtty_session}	#{@roamtty_agent}' 2>/dev/null |
    awk -F '\t' -v id="$sid" '$2 == id { split($3, a, "|"); if (a[3] == "codex") { print $1; exit } }')
  if [ -z "$TMUX_PANE" ] && [ -n "$hook_cwd" ]; then
    canon_cwd=$(cd "$hook_cwd" 2>/dev/null && pwd -P || printf '%s' "$hook_cwd")
    TMUX_PANE=$(tmux list-panes -a -F '#{pane_id}	#{@roamtty_session}	#{@roamtty_agent}	#{@roamtty_codex_cwd}	#{pane_current_path}	#{@roamtty_codex_start}' 2>/dev/null |
      awk -F '\t' -v cwd="$canon_cwd" -v raw="$hook_cwd" '
        $2 == "" {
          split($3, a, "|")
          if (a[3] == "codex" && ($4 == cwd || $4 == raw || $5 == cwd || $5 == raw)) {
            ts = $6 + 0
            if (ts >= best_ts) { best_ts = ts; best = $1 }
          }
        }
        END { if (best != "") print best }')
    if [ -z "$TMUX_PANE" ] && [ "$event" = start ]; then
      TMUX_PANE=$(tmux list-panes -a -F '#{pane_id}	#{@roamtty_agent}	#{@roamtty_codex_cwd}	#{pane_current_path}' 2>/dev/null |
        awk -F '\t' -v cwd="$canon_cwd" -v raw="$hook_cwd" '
          {
            split($2, a, "|")
            if (a[3] == "codex" && ($3 == cwd || $3 == raw || $4 == cwd || $4 == raw)) { count++; pane = $1 }
          }
          END { if (count == 1) print pane }')
    fi
  fi
  [ -n "$TMUX_PANE" ] || exit 0
  prev_sid=$(get @roamtty_session)
  put @roamtty_session "$sid"
  if [ -n "$tpath" ]; then put @roamtty_transcript "$tpath"
  elif [ "$sid" != "$prev_sid" ]; then tmux set-option -u -q -t "$TMUX_PANE" @roamtty_transcript 2>/dev/null; fi
else
  # The session a background Claude Code resumed is in its command line ("--resume …/<id>.jsonl"); the hook may run
  # under a shell or two below it.
  pid=$PPID resumed=
  for _ in 1 2 3 4; do
    [ -n "$pid" ] && [ "$pid" -gt 1 ] 2>/dev/null || break
    resumed=$(ps -ww -o args= -p "$pid" 2>/dev/null | sed -nE 's/.*--resume[= ]+([^ ]*\/)?([0-9a-fA-F-]{36})(\.jsonl)?( .*)?$/\2/p')
    [ -z "$resumed" ] || break
    pid=$(ps -o ppid= -p "$pid" 2>/dev/null | tr -d ' ')
  done
  [ -n "$resumed" ] || exit 0
  TMUX_PANE=$(tmux list-panes -a -F '#{pane_id} #{@roamtty_session}' 2>/dev/null | awk -v id="$resumed" '$2 == id { print $1; exit }')
  [ -n "$TMUX_PANE" ] || exit 0
fi

# state|since|agent|tool|detail; "since" keeps the time the state began while it repeats.
record() {
  now=$(date +%s)
  case "$(get @roamtty_agent)" in "$1|"*) now=$(get @roamtty_agent | cut -d '|' -f 2) ;; esac
  put @roamtty_agent "$1|$now|$agent|$2|$3"
}

# Claude Code runs several sessions for one tmux session once it has background jobs: the one in the pane and any number
# outside it. Codex and Grok have one session per pane.
if [ "$agent" = claude ]; then
  me=$(field session_id 64)
  if [ -z "$in_pane" ]; then
    # A job does not speak for a pane that now runs another agent.
    case "$(get @roamtty_agent | cut -d '|' -f 3)" in ''|claude) ;; *) exit 0 ;; esac
    case "$event" in
      # Spare processes start before any task, and a job starting says nothing about the pane.
      start) exit 0 ;;
      # A job's end leaves the pane's options. Stopped mid-turn, nothing else would say that the work is over.
      end)
        if [ "$(get @roamtty_owner)" = "$me" ]; then
          case "$(get @roamtty_agent)" in working\|*|waiting\|*) record idle "" "" ;; esac
        fi
        exit 0 ;;
    esac
  fi
  case "$event" in
    start|prompt|tool|post|ask) put @roamtty_owner "$me" ;;
    # Only the session that reported last says the work stopped or asks for anything: the one left in the pane notifies
    # while a job works.
    stop|notify)
      owner=$(get @roamtty_owner)
      [ -z "$owner" ] || [ "$owner" = "$me" ] || exit 0 ;;
  esac
fi

case "$event" in
  start)
    for option in @roamtty_worked @roamtty_reply; do tmux set-option -u -q -t "$TMUX_PANE" "$option" 2>/dev/null; done
    if [ -z "$sid" ] && [ -z "$tpath" ]; then
      for option in @roamtty_session @roamtty_transcript; do tmux set-option -u -q -t "$TMUX_PANE" "$option" 2>/dev/null; done
    fi
    record idle "" "" ;;
  prompt)
    # Antigravity fires PreInvocation before every model call in a turn; invocationNum > 0 continues the current turn.
    if [ "$agent" = agy ]; then
      inv=$(printf '%s' "$input" | sed -nE 's/(^|.*[^\\])"invocationNum"[[:space:]]*:[[:space:]]*([0-9]+).*/\2/p' | head -n 1)
      if [ -n "$inv" ] && [ "$inv" != 0 ]; then
        current=$(get @roamtty_agent)
        record working "$(printf '%s' "$current" | cut -d '|' -f 4)" "$(printf '%s' "$current" | cut -d '|' -f 5)"
        exit 0
      fi
    fi
    # Claude Code also submits "<task-notification>…" itself when a background task ends: that is no task of the user's.
    # Codex voice turns submit "<realtime_delegation><input>…</input>…</realtime_delegation>", and emit a housekeeping
    # "<source>transcript_tail_flush</source>" turn when voice ends (ignore tail flush so it never wipes the real reply).
    task=$(field 'prompt|lastUserInput' 200)
    if [ "$agent" = codex ]; then
      raw_task=$(field 'prompt|lastUserInput' 500)
      case "$raw_task" in
        *'<source>transcript_tail_flush</source>'*) exit 0 ;;
        '<realtime_delegation>'*'<input>'*)
          task=$(printf '%s' "$raw_task" | sed -E 's/^.*<input>//; s/<\/input>.*$//; s/^[[:space:]]+//; s/[[:space:]]+$//' | cut -c1-200) ;;
      esac
    fi
    prev_task=$(get @roamtty_task)
    case "$task" in "<"*) ;; *) [ -z "$task" ] || put @roamtty_task "$task" ;; esac
    # A turn starts: the time it began, for how long it worked once it stops. A turn that waited for background work
    # (see stop) goes on when that work ends and wakes the agent.
    case "$agent:$task:$(get @roamtty_agent)" in
      *:"<"*:working\|*) ;;
      agy:*:working\|*\|Background\|*) [ -z "$task" ] || [ "$task" = "$prev_task" ] || put @roamtty_turn "$(date +%s)" ;;
      *) put @roamtty_turn "$(date +%s)" ;;
    esac
    for option in @roamtty_worked @roamtty_reply; do tmux set-option -u -q -t "$TMUX_PANE" "$option" 2>/dev/null; done
    record working "" "" ;;
  tool)
    tool=$(field 'tool_name|toolName' 40)
    if [ -z "$tool" ] && [ "$agent" = agy ]; then
      tool=$(agy_tool_name)
    fi
    detail=$(field 'command|CommandLine' 120)
    [ -n "$detail" ] || detail=$(field 'file_path|filePath|path|Path' 120)
    [ -n "$detail" ] || detail=$(field 'pattern|query|question' 120)
    [ -n "$detail" ] || detail=$(field url 120)
    [ -n "$detail" ] || detail=$(field 'description|Description|toolSummary|Role' 120)
    # Codex edits files with a patch as its command: the file it changes says more.
    case "$tool" in
      apply_patch) detail=$(printf '%s' "$detail" | sed -nE 's/^\*\*\* Begin Patch \*\*\* (Add|Update|Delete) File: ([^ ]+).*/\2/p') ;;
    esac
    # Antigravity blocks on ask_question until the user picks an answer.
    if [ "$agent" = agy ] && [ "$tool" = ask_question ]; then
      record waiting "$tool" "$detail"
    else
      record working "$tool" "$detail"
    fi ;;
  post)
    # The finished tool stays shown while the agent works on, until the next tool, a new prompt or the turn's end:
    # most tools end within a second, too quickly for the app to see them otherwise.
    current=$(get @roamtty_agent)
    record working "$(printf '%s' "$current" | cut -d '|' -f 4)" "$(printf '%s' "$current" | cut -d '|' -f 5)" ;;
  ask)
    # Codex asks for permission with a PermissionRequest hook.
    tool=$(field 'tool_name|toolName' 40)
    detail=$(field command 120)
    [ -n "$detail" ] || detail=$(field description 120)
    record waiting "$tool" "$detail" ;;
  notify)
    # Agents also notify when idle for a minute (Grok after a turn that reported no end too); a request for permission
    # waits, idleness settles. Claude Code's older notifications only say so in their message.
    kind=$(field 'notification_type|notificationType' 40)
    # Not while background work is to wake it (see stop): the agent only looks idle.
    case "$kind" in idle_prompt) [ "$(get @roamtty_agent | cut -d '|' -f 4)" = Background ] || record idle "" ""; exit 0 ;; esac
    case "$kind:$(field message 200)" in
      permission_prompt:*|*ermission*|*pprov*)
        # The message is generic: the tool about to run says more.
        current=$(get @roamtty_agent)
        tool=$(printf '%s' "$current" | cut -d '|' -f 4)
        if [ -n "$tool" ]; then record waiting "$tool" "$(printf '%s' "$current" | cut -d '|' -f 5)"
        else record waiting "" "$(field message 120)"; fi ;;
    esac ;;
  stop)
    # The start of the turn's answer, for the session list; Claude, Codex and Grok pass it directly, Antigravity writes
    # it to transcriptPath.
    reply=$(field 'last_assistant_message|lastAssistantMessage' 400)
    if [ -z "$reply" ] && [ "$agent" = agy ]; then
      tpath=$(field transcriptPath 400)
      if [ -n "$tpath" ] && [ -r "$tpath" ]; then
        last_line=$(tail -n 30 "$tpath" 2>/dev/null | grep '"type":"PLANNER_RESPONSE"' | tail -n 1)
        if [ -n "$last_line" ]; then
          saved_input=$input
          input=$last_line
          reply=$(field content 400)
          input=$saved_input
        fi
      fi
    fi
    [ -n "$reply" ] || reply=$(field error_details 200)
    [ -n "$reply" ] || reply=$(field error 200)
    [ -z "$reply" ] || put @roamtty_reply "$reply"
    # Claude Code and Grok list the background work still running (shells, monitors, subagents), which wakes the
    # agent when it ends: the turn is not over yet. The first task says what it waits for.
    tasks=$(printf '%s' "$input" | sed -nE 's/.*"(background_tasks|backgroundTasks)"[[:space:]]*:[[:space:]]*\[[[:space:]]*\{([^}]*).*/\2/p' | head -n 1)
    if [ -n "$tasks" ]; then
      input="{$tasks}"
      detail=$(field command 120)
      [ -n "$detail" ] || detail=$(field description 120)
      record working Background "$detail"
      exit 0
    fi
    if [ "$agent" = agy ] && printf '%s' "$input" | grep -qE '"fullyIdle"[[:space:]]*:[[:space:]]*false' &&
      [ "$(field terminationReason 40)" = NO_TOOL_CALL ]; then
      record working Background ""
      exit 0
    fi
    # How long the turn worked, in seconds; Claude Code shows it as "Worked for …".
    # Ignore Codex housekeeping stops (e.g. transcript_tail_flush) that carry no reply when the pane is already idle.
    if [ "$agent" = codex ] && [ -z "$reply" ]; then
      case "$(get @roamtty_agent)" in idle\|*) exit 0 ;; esac
    fi
    turn=$(get @roamtty_turn)
    case "$turn" in ''|*[!0-9]*) ;; *) put @roamtty_worked "$(( $(date +%s) - turn ))" ;; esac
    record idle "" "" ;;
  end)
    for option in @roamtty_agent @roamtty_task @roamtty_turn @roamtty_worked @roamtty_reply @roamtty_owner @roamtty_transcript @roamtty_codex_cwd @roamtty_codex_start; do
      tmux set-option -u -q -t "$TMUX_PANE" "$option" 2>/dev/null
    done ;;
esac
exit 0
