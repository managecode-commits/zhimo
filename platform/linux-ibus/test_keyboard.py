#!/usr/bin/env python3
# Copyright © 2026 立方田 <managecode@gmail.com>
"""Exercise the actual IBus event handler without registering a desktop IME."""
import unittest
from types import SimpleNamespace
from zhimo_ibus import IBus, ZhimoEngine


class KeyboardTests(unittest.TestCase):
    def fixture(self, pinyin=True, composing=False, cursor=0):
        events = []
        def record(name):
            return lambda value: events.append((name, value)) or []
        obj = SimpleNamespace(
            runtime=SimpleNamespace(feed=record('feed'), command=record('command')),
            pinyin=pinyin, composing=composing, scope=0, caps_lock=False,
            candidates=list(range(20)),
            lookup_table=SimpleNamespace(get_page_size=lambda: 9, get_cursor_pos=lambda: cursor),
            close_handwriting=lambda: None, update_context=lambda: True,
            publish_mode=lambda: events.append(('caps', None)),
            apply_actions=lambda _: None, toggle_mode=lambda: events.append(('toggle', None)),
            select_candidate_at=lambda i: events.append(('select', i)) or True,
        )
        return obj, events

    def key(self, obj, key, state=0):
        return ZhimoEngine.do_process_key_event(obj, key, 0, state)

    def test_english_characters_are_native(self):
        obj, events = self.fixture(False)
        for ch in 'Hello123!@#_+\'"':
            self.assertFalse(self.key(obj, ord(ch)))
        self.assertFalse(self.key(obj, IBus.KEY_KP_1))
        self.assertEqual(events, [])

    def test_plain_text_paste_shortcut_is_preserved(self):
        obj, events = self.fixture()
        self.assertFalse(self.key(obj, IBus.KEY_v, IBus.ModifierType.CONTROL_MASK | IBus.ModifierType.SHIFT_MASK))
        self.assertEqual(events, [])

    def test_shift_space_toggle_but_not_control_shift_space(self):
        obj, events = self.fixture(False)
        self.assertTrue(self.key(obj, IBus.KEY_space, IBus.ModifierType.SHIFT_MASK))
        self.assertFalse(self.key(obj, IBus.KEY_space, IBus.ModifierType.SHIFT_MASK | IBus.ModifierType.CONTROL_MASK))
        self.assertEqual(events, [('toggle', None)])

    def test_pinyin_letters_and_separator(self):
        obj, events = self.fixture()
        for ch in "NI'hao":
            self.assertTrue(self.key(obj, ord(ch)))
        self.assertEqual(events, [('feed', c) for c in "ni'hao"])

    def test_numbers_select_current_page(self):
        obj, events = self.fixture(composing=True, cursor=10)
        self.assertTrue(self.key(obj, IBus.KEY_1))
        self.assertEqual(events, [('select', 9)])

    def test_space_selects_highlighted_candidate(self):
        obj, events = self.fixture(composing=True, cursor=4)
        self.assertTrue(self.key(obj, IBus.KEY_space))
        self.assertEqual(events, [('select', 4)])

    def test_return_uses_raw_commit_command_not_candidate_selection(self):
        for key in (IBus.KEY_Return, IBus.KEY_KP_Enter):
            obj, events = self.fixture(composing=True, cursor=4)
            self.assertTrue(self.key(obj, key))
            self.assertEqual(events, [('command', 1)])
            obj, events = self.fixture(composing=False)
            self.assertFalse(self.key(obj, key))
            self.assertEqual(events, [])

    def test_punctuation_closes_before_forwarding(self):
        for ch in ',.!"0':
            obj, events = self.fixture(composing=True, cursor=2)
            self.assertFalse(self.key(obj, ord(ch)))
            self.assertEqual(events, [('select', 2)])

    def test_idle_numbers_symbols_and_password_pass(self):
        obj, events = self.fixture()
        for ch in '0123456789.!"':
            self.assertFalse(self.key(obj, ord(ch)))
        obj.scope = 1
        self.assertFalse(self.key(obj, ord('n')))
        self.assertEqual(events, [])

    def mode_fixture(self):
        obj, events = self.fixture()
        obj.mode_property = IBus.Property.new('InputMode', IBus.PropType.NORMAL,
            IBus.Text.new_from_string('中'), '', IBus.Text.new_from_string('切换'),
            True, True, IBus.PropState.UNCHECKED, None)
        obj.mode_properties = IBus.PropList()
        obj.mode_properties.append(obj.mode_property)
        obj.register_properties = lambda _: events.append(('register', None))
        obj.update_property = lambda _: events.append(('update', obj.mode_property.get_symbol().get_text()))
        obj.publish_mode = lambda register=False: ZhimoEngine.publish_mode(obj, register)
        obj.runtime.pinyin_engine = 'rime'
        obj.runtime.switch_engine = lambda engine: events.append(('engine', engine)) or []
        obj.reset_composition = lambda: None
        obj.toggle_mode = lambda: ZhimoEngine.toggle_mode(obj)
        return obj, events

    def test_visible_mode_property(self):
        obj, events = self.mode_fixture()
        obj.publish_mode(register=True)
        self.assertEqual(obj.mode_property.get_key(), 'InputMode')
        self.assertEqual(obj.mode_property.get_symbol().get_text(), '中')
        self.assertEqual(obj.mode_property.get_label().get_text(), '中文拼音')
        self.assertIn(('register', None), events)

    def test_mouse_and_keyboard_share_mode_state(self):
        obj, events = self.mode_fixture()
        ZhimoEngine.do_property_activate(obj, 'InputMode', 0)
        self.assertFalse(obj.pinyin)
        self.assertEqual(obj.mode_property.get_symbol().get_text(), '英')
        self.key(obj, IBus.KEY_space, IBus.ModifierType.SHIFT_MASK)
        self.assertTrue(obj.pinyin)
        self.assertEqual(obj.mode_property.get_symbol().get_text(), '中')
        self.assertIn(('engine', 'latin'), events)
        self.assertIn(('engine', 'rime'), events)

    def test_focus_republishes_mode(self):
        obj, events = self.mode_fixture()
        ZhimoEngine.do_focus_in(obj)
        self.assertIn(('register', None), events)

    def test_password_disables_mouse_switch(self):
        obj, events = self.mode_fixture()
        obj.scope = 1
        obj.publish_mode()
        ZhimoEngine.do_property_activate(obj, 'InputMode', 0)
        self.assertFalse(obj.mode_property.get_sensitive())
        self.assertTrue(obj.pinyin)
        self.assertFalse(any(name == 'engine' for name, _ in events))

    def test_candidate_click_uses_current_page_offset(self):
        obj, events = self.fixture(composing=True, cursor=10)
        ZhimoEngine.do_candidate_clicked(obj, 1, 1, 0)
        self.assertEqual(events, [('select', 10)])

    def test_native_pagination_fallback_when_local_table_hits_boundary(self):
        obj, events = self.fixture(composing=True, cursor=0)
        obj.native_page = 1
        obj.native_has_next = True
        obj.lookup_table = SimpleNamespace(
            get_page_size=lambda: 9,
            get_cursor_pos=lambda: 0,
            page_up=lambda: False,
            page_down=lambda: False,
        )
        ZhimoEngine.do_page_down(obj)
        ZhimoEngine.do_page_up(obj)
        self.assertEqual(events, [('command', 7), ('command', 6)])

    def test_chinese_punctuation_ctrl_period_quotes_and_smart_decimal(self):
        obj, events = self.fixture(composing=False)
        committed = []
        obj.chinese_punctuation = True
        obj.double_quote_open = False
        obj.single_quote_open = False
        obj.last_was_digit = False
        obj.commit_text = lambda text: committed.append(text.get_text())
        obj.toggle_punctuation = lambda: ZhimoEngine.toggle_punctuation(obj)
        self.assertTrue(self.key(obj, ord(',')))
        self.assertTrue(self.key(obj, ord('.')))
        self.assertTrue(self.key(obj, ord('"')))
        self.assertTrue(self.key(obj, ord('"')))
        # Digit followed by period keeps half-width decimal point (3.14).
        self.assertFalse(self.key(obj, ord('3')))
        self.assertFalse(self.key(obj, ord('.')))
        # Ctrl+. toggles Chinese punctuation off.
        self.assertTrue(self.key(obj, IBus.KEY_period, IBus.ModifierType.CONTROL_MASK))
        self.assertFalse(obj.chinese_punctuation)
        self.assertFalse(self.key(obj, ord(',')))
        self.assertEqual(committed, ['，', '。', '“', '”'])

    def test_minus_equal_paging_and_shift_tap_toggle(self):
        obj, events = self.fixture(composing=True)
        obj.do_page_up = lambda: events.append(('page_up', None))
        obj.do_page_down = lambda: events.append(('page_down', None))
        obj.do_cursor_up = lambda: None
        obj.do_cursor_down = lambda: None
        self.assertTrue(self.key(obj, IBus.KEY_minus))
        self.assertTrue(self.key(obj, IBus.KEY_equal))
        self.assertEqual(events, [('page_up', None), ('page_down', None)])
        # Solo Shift press+release toggles mode; Shift+A must not toggle.
        obj.shift_tap_toggle = True
        obj.shift_tap_candidate = False
        obj.composing = False
        self.assertFalse(self.key(obj, IBus.KEY_Shift_L))
        self.assertTrue(self.key(obj, IBus.KEY_Shift_L, IBus.ModifierType.RELEASE_MASK))
        self.assertIn(('toggle', None), events)
        events.clear()
        self.assertFalse(self.key(obj, IBus.KEY_Shift_L))
        self.assertFalse(self.key(obj, IBus.KEY_A, IBus.ModifierType.SHIFT_MASK))
        self.assertFalse(self.key(obj, IBus.KEY_Shift_L, IBus.ModifierType.RELEASE_MASK))
        self.assertNotIn(('toggle', None), events)


if __name__ == '__main__':
    unittest.main()
