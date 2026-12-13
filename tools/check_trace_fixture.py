#!/usr/bin/env python3
"""Compare a Pixel test walk against the independent native fixture log. No phone access."""

import argparse
import json
from pathlib import Path

from ui_trace import CLICKS, Trace, require, words


def check(recording, truth):
    """Compare actual touchscreen times, callbacks, labels, card identity and observed postconditions."""
    trace = Trace(recording)
    require(trace.end and trace.end["reason"] in {"user", "screen_off", "locked"}, "session did not finish")
    actions = []
    previous = -1
    for line in truth.read_text(encoding="utf-8").splitlines():
        time, fact = line.split("\t", 1)
        # The fixture appends across boots, but Android uptime restarts at zero.
        stamp = int(time)
        if fact == "start" and stamp < previous:
            actions.clear()
        previous = stamp
        if trace.start["t"] <= stamp <= trace.end["t"]:
            actions.append((stamp, *fact.partition(" ")[::2]))
    # 1. Gesture times come from the target app, with no access to collector output.
    downs = [int(value) for _, kind, value in actions if kind == "down"]
    touches = [e for e in trace.rows if e.get("kind") == "touch"]
    require(len(downs) == 26, f"expected 26 test touches, fixture saw {len(downs)}")
    require(downs == [e["t"] for e in touches], "touch time mismatch")
    expected = [(t, k, v) for t, k, v in actions if k in {"click", "long", "check"}]
    clicks = [e for e in trace.rows if e.get("kind") in CLICKS]
    require(len(expected) == len(clicks) == 21, f"fixture callbacks {len(expected)}, Android {len(clicks)}")
    skew = []
    for (time, kind, value), event in zip(expected, clicks):
        require(event["kind"] == ("long_click" if kind == "long" else "click"), "action kind mismatch")
        skew.append(abs(time - event["t"]))
        if kind == "check":
            require(event["source"]["checked"] == (value == "true"), "wrong check state")
        else:
            require(value in event.get("labels", []), f"event label missing at {event['seq']}")
    require(max(skew) < 250, "callback over 250 ms from target app")
    # 2. The same button caption occurs on several cards. Compare the matched row with the app's own log.
    cards = [value for _, kind, value in actions if kind == "card"]
    opened = [e for e in clicks if "Open" in e.get("labels", [])]
    require(len(cards) == len(opened) == 3, "three card choices required")
    for card, event in zip(cards, opened):
        target = trace.context(event)["target"]
        require(any(card in peer["labels"] for peer in target.get("siblings", [])), "wrong card")
    # 3. A dismissed list item may never emit a click. Test the actual before/after evidence separately.
    def labels(frame):
        return {w for node in trace.frames[frame]["nodes"] for w in words(node)}

    results = [v for _, k, v in actions if k == "state"]
    require(results == ["剩余 59:59", "未设置定时"], "timer test did not exercise both outcomes")
    for marker, result in zip((touches[1], touches[3]), results):
        context = trace.context(marker)
        require({"60 分钟", "取消定时"} <= labels(context["before"]), "missing menu")
        require(any(result in labels(i) for i in context["following_frames"]), "missing timer result")
    require(any("搜索结果 · MoonRiver37" in labels(i) for i in trace.frames), "missing committed search")
    require("never-record-fixture-field" not in json.dumps(trace.rows), "password fixture exposed")
    pulses = [t for t, k, v in expected if k == "click" and v == "Pulse"]
    require(len(pulses) == 12, "missing rapid click sequence")
    # 4. Check what an agent actually gets. A completed scan is not required between rapid taps.
    steps = [r for r in trace.timeline(actions_only=True) if "seq" in r]
    require([r.get("near_touch", r["seq"]) for r in steps] == [e["seq"] for e in touches],
            "action index skipped, repeated or mispaired a touch")
    rapid_updates = 0
    late_reads = []
    for index, step in enumerate(steps[9:21], 1):
        expected_text = f"累计 {index}"
        values = [u.get("text") for u in step.get("source_updates", [])]
        # A delayed live read is still part of the archive, but cannot stand in for the old state.
        require(len(step.get("nearby", {}).get("content", [])) == 1, f"missing or duplicate change at tap {index}")
        if step.get("late_sources"):
            seq, = step["late_sources"]
            change = trace.events[seq]
            next_touch = touches[9 + index]
            require(change.get("source_at", change["seen"]) >= next_touch["t"], "early update labelled late")
            require(not values, f"late value attached to tap {index}")
            late_reads.append({"tap": index, "seq": seq, "value_matches": change["source"].get("text") == expected_text})
        else:
            require(values == [expected_text], f"rapid tap {index} has updates {values}")
            rapid_updates += 1
    for step, result in zip((steps[1], steps[3]), results):
        require(any(u.get("text") == result for u in step.get("source_updates", [])),
                "timer result not linked in action index")
    require({"focus", "edit"} <= steps[21]["nearby"].keys(), "missing focus or edit signals")
    require(all("scroll" in step["nearby"] for step in steps[23:25]), "missing scroll signals")
    require(all("text" not in n for f in trace.frames.values() for n in f["nodes"]
                if n.get("editable") and n.get("focused")), "focused input exposed")
    return {**trace.summary(), "touch_times_matched": len(downs), "callbacks_matched": len(clicks),
            "largest_callback_skew_ms": max(skew), "cards_matched": len(cards), "timer_outcomes": len(results),
            "indexed_steps": len(steps), "rapid_clicks": len(pulses),
            "rapid_updates_before_next_input": rapid_updates, "rapid_late_reads": late_reads,
            "shortest_interval_ms": min(b - a for a, b in zip(pulses, pulses[1:])),
            "dialog_touches_with_click": sum(e["seq"] in trace.near for e in (touches[1], touches[3]))}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("recording", type=Path)
    parser.add_argument("truth", type=Path)
    args = parser.parse_args()
    print(json.dumps(check(args.recording, args.truth), ensure_ascii=False))
