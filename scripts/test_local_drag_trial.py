"""Local probe transport and result checks. No device, network or external commands."""
import io
import json
import unittest

import local_drag_trial as drag


SOURCE = "a" * 40


def request(number=1, **changes):
    data = dict(source_sha=SOURCE, scenario="left-to-right", id=number,
                x=201, y=401, dx=100, dy=0)
    if number == 2:
        data.update(dx=0, dy=-120)
    if number == 5:
        data.update(dx=0, dy=0)
    return {**data, **changes}


def status(data):
    return b"INSTRUMENTATION_STATUS: stream=DRAG_REQUEST:" + json.dumps(data).encode() + b"\r\n"


class DragRequestTest(unittest.TestCase):
    def test_rotated_command_timing_counts_round_trip_and_still_releases_on_error(self):
        now = 0
        events = []

        def advance(duration):
            nonlocal now
            self.assertGreaterEqual(duration, 0)
            now += duration

        def send(x, y, pressed):
            events.append((x, y, pressed, now))
            advance(0.040)

        drag.drive_finger(request(4), (1080, 2400), send, lambda: now, advance)
        self.assertEqual(events[0], (678, 201, True, 0))
        self.assertEqual(events[-1], (678, 201, False, 0.75))
        self.assertEqual(sum(not row[2] for row in events), 1)
        for number in (1, 2):
            events.clear()
            now = 0
            drag.drive_finger(request(number), (1080, 2400), send, lambda: now, advance)
            self.assertEqual(events[-1][3], 1.2)
        events.clear()
        now = 0
        drag.drive_finger(request(5), (1080, 2400), send, lambda: now, advance)
        self.assertEqual(events, [(678, 201, True, 0), (678, 201, False, 0.075)])
        events.clear()
        with self.assertRaises(RuntimeError):
            drag.drive_finger(request(dx=2800), (1080, 2400), send, lambda: now, advance)
        self.assertFalse(events)

        def fail_move(x, y, pressed):
            send(x, y, pressed)
            if len(events) == 2:
                raise RuntimeError("Interrupted")

        with self.assertRaises(RuntimeError):
            drag.drive_finger(request(), (1080, 2400), fail_move, lambda: now, advance)
        self.assertEqual([row[2] for row in events], [True, True, False])

    def test_fresh_complete_marker_only(self):
        for number in range(1, 6):
            data = request(number)
            self.assertEqual(drag.decode_request(status(data), SOURCE, number), data)
        self.assertIsNone(drag.decode_request(b"INSTRUMENTATION_STATUS_CODE: 1\n", SOURCE, 1))
        for line in (status(request())[:-2], b"DRAG_REQUEST:{}\n", status(request(2)),
                     status(request(source_sha="b" * 40)), status(request(scenario="top-to-bottom")),
                     status(request(dx=0)), status(request(x=True)), status(request(x="201"))):
            with self.assertRaises(RuntimeError):
                drag.decode_request(line, SOURCE, 1)
        with self.assertRaises(RuntimeError):
            drag.decode_request(status(request(5, dy=1)), SOURCE, 5)
        with self.assertRaises(RuntimeError):
            drag.decode_request(status(request(1)), SOURCE, 2)

    def test_steps_reach_turn_and_return_before_release_without_a_second_down(self):
        steps = drag.motion_steps(request(4))
        self.assertEqual(steps[-1][1:], (201, 401))
        self.assertEqual(max(x for _, x, _ in steps), 301)
        self.assertEqual(sum(x == 301 for _, x, _ in steps), 1)
        self.assertTrue(all(0 < t < 0.75 for t, _, _ in steps))
        self.assertEqual([t for t, _, _ in steps], sorted(set(t for t, _, _ in steps)))
        self.assertEqual(drag.motion_steps(request(1))[-1][1:], (301, 401))
        self.assertEqual(drag.motion_steps(request(2))[-1][1:], (201, 281))
        self.assertEqual(drag.motion_steps(request(5)), [])
        self.assertEqual(drag.motion_steps(request(5, covered=True)), [(0.035, 189, 401)])

    def test_guest_clock_crosses_second_boundary_without_persisting_positions(self):
        down = "[  121.500100] EV_ABS ABS_MT_TRACKING_ID 00000002\n"
        move = "[  121.505000] EV_ABS ABS_MT_POSITION_X 00000175\n"
        up = "[  122.250340] EV_ABS ABS_MT_TRACKING_ID ffffffff\n"
        stats = drag.contact_stats(down + move + up)
        self.assertEqual(stats, {"press_us": 121500100, "release_us": 122250340})
        markers = []
        drag.collect_contact_markers(io.BytesIO((down + move * 500 + up).encode()), markers)
        self.assertEqual(markers, [down, up])
        for events in (down, up + down, down + up + down + up, down + "SYN_DROPPED\n" + up):
            with self.assertRaises(RuntimeError):
                drag.contact_stats(events)


class DragProofTest(unittest.TestCase):
    def setUp(self):
        self.observations = [
            {"selected_run_duration_seconds": 0}, {"approval_outcome": "ready", "automatic_menu_return_verified": True},
            {"approved_direction": "left-to-right"}, {"unlimited_verified": True, "unlimited_elapsed_ms": 21100},
        ]
        self.contacts = []
        for number, mode in enumerate(["live", "live", "delayed", "delayed", "tap"], 1):
            self.observations.append(dict(drag_id=number, mode=mode, both_verified=True,
                                          duplicate_free=True, before_release=number <= 2))
            start = number * 2_000_000
            hold = {"live": 1200000, "delayed": 750000, "tap": 75000}[mode]
            self.contacts.append(dict(id=number, press_us=start, release_us=start + hold))

        self.observations.append(dict(solid_ring_verified=True, ring_samples=48, marker_error_half_px=2))

    def test_coordinate_only_rejects_live_or_unproven_replay(self):
        with self.assertRaises(RuntimeError):
            drag.verify_trial(self.observations, self.contacts, coordinates=True)
        for item in self.observations:
            if item.get("mode") == "live":
                item.update(mode="delayed", before_release=False)
        drag.verify_trial(self.observations, self.contacts, coordinates=True)
        with self.assertRaises(RuntimeError):
            drag.match_probe_times([dict(drag_id=1, direct_first_ms=3400, replica_first_ms=3250)], self.contacts)

    def test_thirty_live_contacts_are_opt_in_and_need_individual_proofs(self):
        with self.assertRaises(RuntimeError):
            drag.verify_trial(self.observations, self.contacts, live_series=True)
        for number in range(6, 36):
            self.observations.append(dict(drag_id=number, mode="live", both_verified=True,
                                          duplicate_free=True, before_release=True))
            start = number * 2_000_000
            self.contacts.append(dict(id=number, press_us=start, release_us=start + 1_200_000))
        drag.verify_trial(self.observations, self.contacts, live_series=True)
        with self.assertRaises(RuntimeError):
            drag.verify_trial(self.observations, self.contacts)
        self.observations[-1]["before_release"] = False
        with self.assertRaises(RuntimeError):
            drag.verify_trial(self.observations, self.contacts, live_series=True)

    def test_requires_full_ring_at_the_received_touch(self):
        for fault in (dict(solid_ring_verified=False), dict(ring_samples=47), dict(marker_error_half_px=3),
                      dict(marker_error_half_px=False), dict(marker_error_half_px=-1)):
            bad = self.observations.copy()
            bad[-1] = dict(bad[-1], **fault)
            with self.assertRaises(RuntimeError):
                drag.verify_trial(bad, self.contacts)

    def test_match_each_probe_to_guest_contact_instead_of_assuming_the_delivery_mode(self):
        changes = [
            dict(drag_id=1, direct_first_ms=2200, replica_first_ms=2205,
                 direct_down_ms=0, replica_down_ms=0, direct_up_ms=0, replica_up_ms=0),
            dict(drag_id=2, direct_first_ms=4300, replica_first_ms=4310,
                 direct_down_ms=0, replica_down_ms=0, direct_up_ms=0, replica_up_ms=0),
            dict(drag_id=3, direct_first_ms=6800, replica_first_ms=6790,
                 direct_down_ms=6780, replica_down_ms=6780, direct_up_ms=7540, replica_up_ms=7540),
            dict(drag_id=4, direct_first_ms=8800, replica_first_ms=8800,
                 direct_down_ms=8760, replica_down_ms=8760, direct_up_ms=9510, replica_up_ms=9510),
            dict(drag_id=5, direct_first_ms=10155, replica_first_ms=10158,
                 direct_down_ms=10100, replica_down_ms=10100, direct_up_ms=10145, replica_up_ms=10145),
        ]
        saved = drag.safe_report({"observations": changes})["observations"]
        self.assertEqual(saved, changes)
        drag.match_probe_times(saved, self.contacts)
        self.assertEqual([item["mode"] for item in saved], ["live", "live", "delayed", "delayed", "tap"])
        self.assertEqual([item["before_release"] for item in saved], [True, True, False, False, False])
        for stale in (dict(direct_first_ms=1999), dict(replica_first_ms=3200), dict(direct_down_ms=2100),
                      dict(replica_up_ms=False), dict(direct_up_ms=2190, replica_up_ms=2190)):
            with self.assertRaises(RuntimeError):
                drag.match_probe_times([dict(changes[0], **stale)], self.contacts)

    def test_unequal_missing_stale_or_cancelled_pointer_times_fail_even_when_both_views_changed(self):
        change = dict(drag_id=3, direct_first_ms=6800, replica_first_ms=6815,
                      direct_down_ms=6780, replica_down_ms=6780, direct_up_ms=7540, replica_up_ms=7540)
        for invalid in (dict(replica_down_ms=6781), dict(direct_up_ms=7539), dict(replica_up_ms=0),
                        dict(direct_down_ms=6600, replica_down_ms=6600),
                        dict(direct_down_ms=6820, replica_down_ms=6820),
                        dict(direct_up_ms=6779, replica_up_ms=6779), dict(direct_up_ms=7540.0)):
            with self.subTest(invalid=invalid), self.assertRaises(RuntimeError):
                drag.match_probe_times([dict(change, **invalid)], self.contacts)
        del change["replica_down_ms"]
        with self.assertRaises(RuntimeError):
            drag.match_probe_times([change], self.contacts)

    def test_two_live_two_delayed_one_tap_each_require_independent_proof(self):
        drag.verify_trial(self.observations, self.contacts)
        for index, change in ((0, {"selected_run_duration_seconds": False}), (3, {"unlimited_elapsed_ms": 20999})):
            bad = self.observations.copy()
            bad[index] = dict(bad[index], **change)
            with self.assertRaises(RuntimeError):
                drag.verify_trial(bad, self.contacts)
        for change in (dict(mode="delayed"), dict(before_release=False), dict(both_verified=False),
                       dict(duplicate_free=False), dict(drag_id=2)):
            bad = self.observations.copy()
            bad[4] = dict(bad[4], **change)
            with self.assertRaises(RuntimeError):
                drag.verify_trial(bad, self.contacts)
        for index in range(len(self.observations)):
            with self.assertRaises(RuntimeError):
                drag.verify_trial(self.observations[:index] + self.observations[index + 1:], self.contacts)
        for contacts in (self.contacts[:-1], self.contacts + self.contacts[-1:],
                         [dict(self.contacts[0], release_us=2999999)] + self.contacts[1:],
                         self.contacts[:-1] + [dict(self.contacts[-1], release_us=10_501_000)]):
            with self.assertRaises(RuntimeError):
                drag.verify_trial(self.observations, contacts)

    def test_stream_sends_each_contact_once_stops_on_stale_marker_and_never_copies_input(self):
        lines = [status(request(i)) for i in range(1, 6)] + [b"INSTRUMENTATION_CODE: -1\n"]

        def input_device(data, panel):
            return {"press_us": 1000 * data["id"], "release_us": 1000 * data["id"] + 900}

        contacts = []
        self.assertIsNone(drag.serve_requests(lines, SOURCE, (1080, 2400), contacts, input_device))
        self.assertEqual([item["id"] for item in contacts], [1, 2, 3, 4, 5])
        self.assertTrue(all(set(item) == {"id", "press_us", "release_us"} for item in contacts))
        contacts.clear()
        failure = drag.serve_requests(lines[:1] + lines, SOURCE, (1080, 2400), contacts, input_device)
        self.assertTrue(failure)
        self.assertEqual([item["id"] for item in contacts], [1])

    def test_second_contact_can_move_to_other_pane_but_never_leave_the_display(self):
        events = []
        def emit(*args):
            events.append(args)
        def play(second):
            drag.drive_burst(request(5, gap_ms=150, second_x=second), (1080, 2400), emit,
                             clock=lambda: 0, sleep=lambda _: None)
        play(1720)
        self.assertEqual(events, [(678, 201, True), (678, 201, False),
                                  (678, 1720, True), (678, 1720, False)])
        events.clear()
        for bad in (2400, -1, True, 1.5, None):
            with self.assertRaises(RuntimeError):
                play(bad)
        self.assertFalse(events)

    def test_routing_cases_must_follow_real_bursts_in_order(self):
        start = [status(request(i)) for i in range(1, 6)]
        taps = [status(request(5, gap_ms=gap)) for gap in drag.BURST_GAPS]
        routes = [status(request(5, routing=case, second_x=1720)) if case in ("quick-reverse", "quick-margin")
                  else status(request(5, routing=case)) for case in
                  ("blank", "reverse", "margin", "inner", "quick-reverse", "quick-margin", "covered", "outer", "corner", "menu-edge", "menu-corner", "stopped", "right-top", "right-bottom")]
        def fire(data, panel):
            if "second_x" in data:
                self.assertEqual((data["second_x"], data["gap_ms"]), (1720, 150))
                return {"press_us": 2000, "release_us": 190000, "measured_gap_us": 150000}
            return {"press_us": 2000, "release_us": 10000}
        for rows in (start + routes, start + taps + routes[1:], start + taps + routes * 2,
                     start + taps + routes[:4] + [status(request(5, routing="quick-reverse"))],
                     start + taps + routes[:6] + routes[7:],
                     start + taps + routes[:7] + routes[8:],
                     start + taps + routes[:8] + routes[9:],
                     start + taps + routes[:9] + routes[10:],
                     start + taps + routes[:10] + routes[11:],
                     start + taps + routes[:11] + routes[12:],
                     start + taps + routes[:-2] + routes[-1:],
                     start + taps + routes[:11] + [status(request(5, routing="stopped", second_x=123))],
                     start + taps + routes[:-1] + [status(request(5, routing="right-bottom", second_x=123))]):
            self.assertTrue(drag.serve_requests(rows + [b"INSTRUMENTATION_CODE: -1\n"], SOURCE,
                                               (1080, 2400), [], fire, bursts=[], routing=[]))
        proof = []
        self.assertIsNone(drag.serve_requests(start + taps + routes + [b"INSTRUMENTATION_CODE: -1\n"],
                                              SOURCE, (1080, 2400), [], fire, bursts=[], routing=proof))
        self.assertEqual([row["case"] for row in proof], list(drag.ROUTING))
        self.assertEqual([row.get("measured_gap_us") for row in proof],
                         [None, None, None, None, 150000, 150000, None, None, None, None, None, None, None, None])
        self.assertTrue(all(set(row) <= {"case", "press_us", "release_us", "measured_gap_us"} for row in proof))

    def test_raw_bounds_and_failure_payload_cannot_escape_into_the_saved_report(self):
        raw = dict(base_commit=SOURCE, scenario="left-to-right", completed=False,
                   error="probe input (201,401)", android_api=36,
                   observations=[*self.observations, {"x": 201, "split_window_bounds": "secret"},
                                 {"drag_id": 2, "mode": "live", "bounds": "private"}])
        safe = drag.safe_report(raw)
        self.assertEqual(safe["observations"], [*self.observations, {"drag_id": 2, "mode": "live"}])
        self.assertNotIn("201", json.dumps(safe))
