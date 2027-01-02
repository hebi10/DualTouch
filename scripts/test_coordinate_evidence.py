import unittest

from ci_coordinate_trial import verify_controls, capture_transitions, failure_windows


class TrialEvidence(unittest.TestCase):
    def setUp(self):
        self.events = [{key: True} for key in (
            "declined_without_permission", "disclosure_reopened_and_end_visible",
            "actual_consent_dialog_tapped", "system_service_enabled_after_confirmation",
            "automatic_menu_return_verified", "unlimited_verified")]
        self.events += [dict(drag_id=index, mode="tap" if index == 5 else "delayed", before_release=False)
                        for index in range(1, 6)]
        self.events += [{"manual_stop_verified": True}, {"single_after_stop_verified": True}]

    def test_failure_window_evidence_omits_unrecognised_fields_and_owners(self):
        source = "a" * 40
        raw = dict(source_commit=source, at_ms=555, application_count=2,
                   applications=[dict(owner="left_probe", focused=False, raw_title="ignored"),
                                 dict(owner="pixel_launcher", focused=True)],
                   foreground="pixel_launcher", focused_launcher_anr=True, raw_input="ignored")
        safe = failure_windows(raw, source)
        self.assertNotIn("raw_input", safe)
        self.assertEqual(safe["applications"], [dict(owner="left_probe", focused=False),
                                                dict(owner="pixel_launcher", focused=True)])
        with self.assertRaises(ValueError):
            failure_windows(raw, "b" * 40)
        for bad in (dict(application_count=3), dict(at_ms=True), dict(foreground=["pixel_launcher"]),
                    dict(applications=[dict(owner="left_probe", focused=False),
                                       dict(owner="unknown.package", focused=True)])):
            with self.assertRaises(ValueError):
                failure_windows(dict(raw, **bad), source)

    def test_does_not_claim_live_or_physical_verification(self):
        result = verify_controls({"observations": self.events})
        self.assertFalse(result["physical_device_verified"])
        self.assertFalse(result["live_drag_supported"])
        self.assertEqual(result["both_before_release"], [False] * 4)

    def test_missing_or_reordered_proof_is_rejected(self):
        for i in range(len(self.events)):
            with self.assertRaises(RuntimeError):
                verify_controls({"observations": self.events[:i] + self.events[i + 1:]})
        with self.assertRaises(RuntimeError):
            verify_controls({"observations": self.events[::-1]})

    def test_probe_events_use_guest_clock_and_never_copy_extra_fields(self):
        from ci_coordinate_trial import probe_events
        lines = ("event=follow_read uptime_ms=51\nevent=pane_focus_layer uptime_ms=52\n"
                 "event=follow_recheck uptime_ms=80 x=5\nevent=unknown uptime_ms=81\n"
                 "event=stop_INPUT_INSPECTION_INCOMPLETE uptime_ms=85\ncapture=true uptime_ms=91")
        self.assertEqual(probe_events(lines), [{"event": "follow_read", "at_ms": 51},
                                             {"event": "pane_focus_layer", "at_ms": 52},
                                             {"event": "stop_INPUT_INSPECTION_INCOMPLETE", "at_ms": 85}])
        self.assertEqual(capture_transitions(lines), [{"enabled": True, "at_ms": 91}])

    def test_probe_hold_and_thumb_diagnostics_never_include_window_text(self):
        from ci_coordinate_trial import probe_events
        lines = ["event=hold_PAIR_CHANGED uptime_ms=1", "event=thumb_paused uptime_ms=2",
                 "event=thumb_private uptime_ms=3", "event=thumb_waiting uptime_ms=4 package=other",
                 "event=hold_123 uptime_ms=5", "event=thumb_state uptime_ms=6"]
        self.assertEqual(probe_events("\n".join(lines)), [
            {"event": "hold_PAIR_CHANGED", "at_ms": 1}, {"event": "thumb_paused", "at_ms": 2},
            {"event": "thumb_state", "at_ms": 6},
        ])

    def test_extra_window_reasons_do_not_copy_window_identity(self):
        from ci_coordinate_trial import probe_events
        lines = [
            "event=extra_WINDOW_IDENTITY_UNVERIFIED uptime_ms=2",
            "event=extra_cache_refresh_requested uptime_ms=3",
            "event=extra_PRIVATE_LABEL uptime_ms=4",
            "event=extra_UNRELATED_APP_WINDOW uptime_ms=5 package=other",
            "event=idle_read_denied uptime_ms=6",
            "event=idle_window_app_approved_focused uptime_ms=7",
            "event=idle_window_unknown_overlap uptime_ms=8 title=private",
        ]
        self.assertEqual(probe_events("\n".join(lines)), [
            {"event": "extra_WINDOW_IDENTITY_UNVERIFIED", "at_ms": 2},
            {"event": "extra_cache_refresh_requested", "at_ms": 3},
            {"event": "idle_read_denied", "at_ms": 6},
            {"event": "idle_window_app_approved_focused", "at_ms": 7},
        ])

    def test_temporary_hold_and_bottom_button_markers_are_fixed_labels(self):
        from ci_coordinate_trial import probe_events
        names = ("focus_gap_wait", "hold_idle", "hold_contact", "hold_pending", "hold_in_flight",
                 "pair_retained", "pair_revoked", "contact_down", "both_clear", "direct_clear",
                 "blocked_DIRECT", "blocked_REPLICA", "tap_submitted", "delivery_complete", "delivery_failed")
        lines = [f"event={name} uptime_ms={i}" for i, name in enumerate(names)]
        lines.extend(("event=blocked_PRIVATE uptime_ms=1", "event=pair_other uptime_ms=2",
                      "event=contact_down uptime_ms=3 x=2", "event=delivery_failed uptime_ms=4 text=private"))
        self.assertEqual(probe_events("\n".join(lines)),
                         [{"event": name, "at_ms": i} for i, name in enumerate(names)])

    def test_drag_phase_markers_allow_only_fixed_names_and_guest_clock(self):
        from ci_coordinate_trial import probe_events
        phases = ["idle_pair_refresh","missing_empty","missing_recheck","drag_inspect","drag_source","drag_target","drag_queue","drag_prepare","drag_built"]
        lines = [f"event={name} uptime_ms={i}" for i, name in enumerate(phases)]
        lines += ["event=drag_source uptime_ms=9 x=1", "event=drag_private uptime_ms=10",
                  "event=drag_built uptime_ms=-2"]
        self.assertEqual(probe_events("\n".join(lines)),
                         [{"event": name, "at_ms": i} for i, name in enumerate(phases)])

    def test_capture_timing_excludes_other_logs_and_input(self):
        lines = "capture=true uptime_ms=51\ncapture=false uptime_ms=62\ncapture=true uptime_ms=70 x=3\n"
        self.assertEqual(capture_transitions(lines), [{"enabled": True, "at_ms": 51}, {"enabled": False, "at_ms": 62}])

    def test_both_paired_taps_must_be_fresh_and_in_order(self):
        import local_drag_trial as drag
        events = [dict(burst_gap_ms=gap, direct_taps=2, replica_taps=2, paired_tap_times_ms=[155, 156, 501, 502])
                  for gap in drag.BURST_GAPS]
        bursts = [dict(gap_ms=gap, first_release_us=149000, release_us=149000+1000*gap)
                  for gap in drag.BURST_GAPS]
        drag.verify_received_bursts(events, bursts)
        for invalid in ([90, 91, 500, 501], [155, 156, 156, 157], [155, 156, 200, 201]):
            with self.assertRaises(RuntimeError):
                drag.verify_received_bursts([dict(events[0], paired_tap_times_ms=invalid), *events[1:]], bursts)

    def test_each_menu_needs_one_button_click_per_pane_and_no_private_input(self):
        import local_drag_trial as drag
        menus = [dict(menu_case=case, resumed=True, menu_counts=[[1, 1, 1, 1]] * 2)
                 for case in ("menu-edge", "menu-corner", "left-bottom-left", "left-bottom-center",
                              "left-bottom-right", "right-top", "right-bottom", "right-bottom-left",
                              "right-bottom-center", "right-bottom-right")]
        def save(rows):
            return drag.safe_report({"observations": rows})["observations"]
        self.assertEqual(save(menus), menus)
        drag.verify_menu_contacts(save(menus))
        for i, menu in enumerate(menus):
            for bad in (dict(resumed=False), dict(menu_case="private"), dict(menu_counts=[[1, 1, 1, 0]] * 2),
                        dict(menu_counts=[[1, 1, 1, 1], [2, 2, 2, 2]]), dict(menu_counts=[[1, 1, 1, True]] * 2),
                        dict(menu_counts=[[1, 1, 1, "private"]] * 2)):
                proof = save([*menus[:i], dict(menu, **bad), *menus[i + 1:]])
                self.assertNotIn("private", str(proof))
                with self.subTest(case=menu["menu_case"], bad=bad), self.assertRaises(RuntimeError):
                    drag.verify_menu_contacts(proof)
            for broken in (menus[:i] + menus[i + 1:], menus[:i] + [menu] + menus[i:]):
                with self.assertRaises(RuntimeError):
                    drag.verify_menu_contacts(save(broken))
        with self.assertRaises(RuntimeError):
            drag.verify_menu_contacts(save(menus[::-1]))

    def test_burst_measurements_are_from_guest_contacts(self):
        import local_drag_trial as drag
        for gap in drag.BURST_GAPS:
            def marker(at, key):
                return f"[  125.{at:03d}000] EV_ABS ABS_MT_TRACKING_ID {key}\n"
            one = marker(0, "00000001") + marker(35, "ffffffff")
            two = marker(gap, "00000002") + marker(gap + 35, "ffffffff")
            self.assertEqual(drag.burst_times(one + two, gap)["measured_gap_us"], gap * 1000)
            for bad in (one, two + one, one + two + one, one + two + "SYN_DROPPED"):
                with self.assertRaises(RuntimeError):
                    drag.burst_times(bad, gap)
            with self.assertRaises(RuntimeError):
                drag.burst_times(one + two, gap + 35)
