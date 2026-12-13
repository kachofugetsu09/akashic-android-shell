"""Offline regressions for action attribution, time ordering and archive integrity."""

import gzip
import json
import tempfile
import unittest
from pathlib import Path

from ui_trace import Trace, match_target


def event(seq, at, kind, segment=1, **extra):
    return dict(type="event", seq=seq, t=at, seen=at, kind=kind, pkg="sample", window=segment,
                segment=segment) | extra


def frame(number, trigger, at, nodes, segment=1):
    return dict(type="frame", frame=number, trigger=trigger, t=at, until=at + 1, segment=segment,
                omissions={}, nodes=nodes, visited=len(nodes))


def button(path, text, y=0):
    return {"path": path, "text": text, "role": "button", "class": "Button",
            "bounds": [0, y, 100, y + 10], "clickable": True}


class TraceTest(unittest.TestCase):
    def archive(self, *rows, end=True, packages=("sample",)):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        path = Path(temp.name) / "trace.jsonl.gz"
        header = dict(type="start", t=1, schema=1, session="test", packages=packages)
        data = [header, *rows]
        if end:
            data.append(dict(type="end", t=100, reason="user",
                             events=sum(r["type"] == "event" for r in rows),
                             frames=sum(r["type"] == "frame" for r in rows)))
        path.write_bytes(gzip.compress(b"".join((json.dumps(r) + "\n").encode() for r in data)))
        return path

    def test_event_label_is_not_replaced_by_toggled_source(self):
        trace = Trace(self.archive(event(1, 5, "window"), frame(1, 1, 6, [button("0", "Expand")]),
                                   event(2, 10, "touch"), frame(2, 2, 11, [button("0", "Collapse")]),
                                   event(3, 14, "click", labels=["Expand"], source=button("0", "Collapse")),
                                   frame(3, 3, 15, [button("0", "Collapse")])))
        click = next(r for r in trace.project() if r.get("kind") == "click")
        self.assertEqual("Expand", click["target"]["node"]["text"])
        self.assertEqual("Collapse", click["source"]["text"])
        self.assertEqual([3], click["following_frames"])
        self.assertEqual("Collapse", click["same_box_after"]["text"])

    def test_rapid_clicks_out_of_delivery_order_do_not_share_outcomes(self):
        trace = Trace(self.archive(event(1, 5, "touch"), event(2, 15, "touch"),
                                   event(3, 12, "click"), event(4, 23, "click"), frame(1, 4, 25, [])))
        self.assertEqual([1, 3, 2, 4], [r["seq"] for r in trace.project() if "seq" in r])
        self.assertEqual({1: 3, 3: 1, 2: 4, 4: 2}, trace.near)
        self.assertEqual([], trace.context(trace.events[3])["following_frames"])
        self.assertEqual([1], trace.context(trace.events[4])["following_frames"])

    def test_reused_button_or_ambiguous_label_is_not_a_target(self):
        nodes = [button("0.1", "Open"), button("0.2", "Open", 20)]
        no_source = {"class": "Button", "labels": ["Open"]}
        self.assertEqual("ambiguous", match_target(no_source, nodes)["match"])
        self.assertEqual("label_candidate", match_target(no_source, nodes[:1])["match"])
        mismatch = {"labels": ["Share"], "source": button("0", "Share")}
        self.assertEqual("label_conflict", match_target(mismatch, nodes)["match"])

    def test_dialog_dismissal_preserves_evidence_without_claiming_a_click(self):
        trace = Trace(self.archive(event(1, 5, "window"), frame(1, 1, 6, [button("0", "60 min")]),
                                   event(2, 10, "touch"), event(3, 12, "window", 2),
                                   frame(2, 3, 14, [button("0", "59:59")], 2),
                                   dict(type="leave", t=16, segment=2), event(4, 18, "window", 3),
                                   frame(3, 4, 20, [button("0", "other")], 3)))
        touch = next(r for r in trace.timeline() if r.get("kind") == "touch")
        self.assertEqual(1, touch["before"])
        self.assertEqual([2], touch["following_frames"])
        self.assertNotIn("near_click", touch)
        self.assertEqual(["60 min"], touch["controls_not_observed"][0]["labels"])
        self.assertNotIn("target", touch)

    def test_later_window_quotes_each_matching_label_once_even_inside_a_description(self):
        view = button("0", "Unrelated")
        view["desc"] = "Video, a full title"
        trace = Trace(self.archive(event(1, 4, "click", labels=["a full title", "a", "a full title"]),
                                   event(2, 8, "window", 2), frame(1, 2, 10, [view], 2),
                                   frame(2, 2, 12, [view], 2)))
        self.assertEqual([{"text": "a full title", "frame": 1, "path": "0",
                           "field": "desc", "exact": False}], trace.context(trace.events[1])["seen_again"])

    def test_scroll_after_a_sample_invalidates_prior_row_for_repeated_button(self):
        node = button("0.1", "Open")
        trace = Trace(self.archive(event(1, 4, "window"), frame(1, 1, 8, [node]), event(2, 10, "scroll"),
                                   event(3, 12, "touch"), event(4, 15, "click", source=node, labels=["Open"])))
        self.assertEqual({"match": "scroll_after_frame"}, trace.context(trace.events[4])["target"])

    def test_missing_child_keeps_a_reference_without_guessing_an_older_target(self):
        node = button("0.1", "Open")
        incomplete = dict(frame(2, 1, 9, []), omissions={"missing_child": 1})
        gap = dict(type="gap", trigger=3, segment=1, t=16, until=18, phase="early", reason="no_active_root")
        later = dict(frame(3, 3, 21, []), omissions={"timeout": 1})
        trace = Trace(self.archive(event(1, 4, "window"), frame(1, 1, 6, [node]), incomplete,
                                   event(2, 12, "touch"), event(3, 15, "click", source=node), gap, later))
        step = trace.context(trace.events[3])
        self.assertEqual((2, 1), (step["before"], step["earlier_frame"]))
        self.assertEqual("unknown", step["target"]["match"])
        self.assertEqual([3], step["partial_frames"])
        self.assertEqual("no_active_root", step["gaps"][0]["reason"])

    def test_action_index_includes_early_changes_but_stops_at_another_app_even_without_a_frame(self):
        trace = Trace(self.archive(event(1, 4, "touch"), event(2, 7, "content", source={"text": "done"}),
                                   event(3, 9, "click"), dict(event(4, 11, "window", 2), pkg="other"),
                                   event(5, 12, "window", 3), frame(1, 5, 13, [], 3),
                                   packages=("sample", "other")))
        action, = (r for r in trace.timeline(actions_only=True) if "seq" in r)
        self.assertEqual(3, action["seq"])
        self.assertEqual(1, action["near_touch"])
        self.assertEqual([{"seq": 2, "text": "done"}], action["source_updates"])
        self.assertEqual({"content": [2]}, action["nearby"])
        self.assertEqual([], action["following_frames"])

    def test_stale_source_and_later_box_are_distinct_observations(self):
        old = button("0", "Waiting")
        new = button("0", "Done")
        trace = Trace(self.archive(
            event(1, 2, "touch"), event(2, 4, "content", source=old, source_at=6),
            frame(1, 2, 7, [new]), event(3, 10, "window", 2),
            frame(2, 3, 12, [button("0", "Other window")], 2),
            event(4, 15, "touch"), event(5, 16, "content", source=old),
            frame(3, 5, 18, [new, button("1", "Ambiguous")]),
            event(6, 22, "touch"), frame(4, 6, 25, [button("0", "Later input")])))
        first, second, third = [r for r in trace.timeline(actions_only=True) if "seq" in r]
        self.assertEqual("Waiting", first["source_updates"][0]["text"])
        self.assertEqual([{"seq": 2, "frame": 1, "path": "0", "text": "Done"}], first["frame_updates"])
        self.assertNotIn("frame_updates", second)
        self.assertNotIn("frame_updates", third)

    def test_late_read_cannot_replace_an_earlier_callback_or_name_its_target(self):
        previous = button("0", "Next")
        trace = Trace(self.archive(
            event(1, 2, "window"), frame(1, 1, 3, [previous]), event(2, 10, "touch"),
            event(3, 12, "content", labels=["Value 5"], source={"text": "Value 6"}, source_at=25),
            event(4, 13, "click", source=previous, seen=26),
            event(5, 20, "touch"), event(6, 22, "content", source={"text": "Value 6"}, source_at=27),
            event(7, 22, "click", source=previous, seen=28)))
        first, second = [r for r in trace.timeline(actions_only=True) if "seq" in r]
        self.assertEqual([{"seq": 3, "labels": ["Value 5"]}], first["event_updates"])
        self.assertEqual([3], first["late_sources"])
        self.assertNotIn("source_updates", first)
        self.assertTrue(first["source_after_boundary"])
        self.assertNotIn("before_control", first)
        self.assertEqual([{"seq": 6, "text": "Value 6"}], second["source_updates"])
        self.assertEqual("Value 6", trace.events[3]["source"]["text"])

    def test_frame_references_are_scoped_and_archives_must_finish(self):
        duplicate = frame(2, 2, 22, [], 2)
        del duplicate["nodes"]
        duplicate["same_as"] = 1
        with self.assertRaisesRegex(ValueError, "frame reference"):
            Trace(self.archive(event(1, 5, "window"), frame(1, 1, 6, []),
                               event(2, 20, "window", 2), duplicate))
        incomplete = Trace(self.archive(event(1, 10, "click"), end=False))
        self.assertEqual("incomplete", list(incomplete.project())[-1]["type"])
        truncated = self.archive(event(1, 10, "click"))
        truncated.write_bytes(truncated.read_bytes()[:-4])
        with self.assertRaisesRegex(ValueError, "trailer"):
            Trace(truncated)

    def test_moved_unchanged_sibling_is_resolved_only_in_the_same_segment(self):
        first = frame(1, 1, 6, [button("0.0", "First"), button("0.1", "Keep")])
        child = button("0.0.0", "Added")
        delta = dict(frame(2, 1, 11, [0, child, 1]), base_frame=1)
        start = event(1, 5, "window")
        trace = Trace(self.archive(start, first, delta))
        self.assertEqual([first["nodes"][0], child, first["nodes"][1]], trace.frames[2]["nodes"])
        self.assertEqual(["0.0.0"], list(next(r for r in trace.project() if r.get("frame") == 2)["shown_or_changed"]))
        with self.assertRaisesRegex(ValueError, "invalid node reference"):
            Trace(self.archive(start, first, dict(delta, nodes=[-1])))
        with self.assertRaisesRegex(ValueError, "invalid base frame"):
            Trace(self.archive(start, first, event(2, 10, "window", 2), dict(delta, segment=2, trigger=2)))


if __name__ == "__main__":
    unittest.main()
