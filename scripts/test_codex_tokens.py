"""Tests of scripts/codex-tokens.py: the generated file and the rgb() companions of the real
stylesheets, and the colour sets' rules (docs/plans/2026-12-10-contest-themes.md) on fixtures
appended here to the real theme.css's text without its own colour sets, never written to a file."""
import importlib.util
import os
import re
import unittest

_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "codex-tokens.py")
_spec = importlib.util.spec_from_file_location("codex_tokens", _path)
ct = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ct)

REAL_THEME_CSS = ct.read(ct.SETS)
# a rule of a colour set on the root, from its selector to the closing brace at a line's start
SET_RULE = re.compile(r"^:root\[data-wlx-style=[^{]*\{.*?^\}\n?", re.M | re.S)
# the real theme.css without its colour sets' rules: the fixtures below add their own, which the real
# ones would otherwise fill in (a companion a fixture leaves out would come from the real set)
THEME_CSS = SET_RULE.sub("", REAL_THEME_CSS)

# Spring as the plan's Palettes table gives it (docs/plans/2026-12-10-contest-themes.md): its rules
# for both modes and for dark; the image grey's link is the "Link on the image grey" row and its
# hover the "… hover" row under it (light: the hover and active tones; dark: the link and its hover)
SPRING = """
:root[data-wlx-style=spring] {
    --color-progressive: #3c7000;
    --color-progressive--hover: #2f5900;
    --color-progressive--active: #224000;
    --background-color-progressive: #3c7000;
    --background-color-progressive--hover: #2f5900;
    --background-color-progressive--active: #224000;
    --background-color-progressive-subtle: #edf6e0;
    --background-color-progressive-subtle--hover: #dfefc9;
    --background-color-progressive-subtle--active: #c7e3a3;
    --border-color-progressive: #3c7000;
    --border-color-progressive--focus: #3c7000;
    --bs-primary-rgb: 60, 112, 0; /* = --background-color-progressive */
    --bs-link-color-rgb: 60, 112, 0; /* = --color-progressive */
    --bs-link-hover-color-rgb: 47, 89, 0; /* = --color-progressive--hover */
    --wlx-link-on-image-rgb: 47, 89, 0; /* = --color-progressive--hover */
    --wlx-link-hover-on-image-rgb: 34, 64, 0; /* = --color-progressive--active */
}
:root[data-wlx-style=spring][data-bs-theme=dark] {
    --color-progressive: #b3d65a;
    --color-progressive--hover: #c9e38a;
    --color-progressive--active: #dcedb3;
    --background-color-progressive-subtle: #1e2b0c;
    --background-color-progressive-subtle--hover: #2b3f12;
    --background-color-progressive-subtle--active: #3a5519;
    --border-color-progressive: #8fb83c;
    --border-color-progressive--focus: #8fb83c;
    --bs-link-color-rgb: 179, 214, 90; /* = --color-progressive */
    --bs-link-hover-color-rgb: 201, 227, 138; /* = --color-progressive--hover */
    --wlx-link-on-image-rgb: 179, 214, 90; /* = --color-progressive */
    --wlx-link-hover-on-image-rgb: 201, 227, 138; /* = --color-progressive--hover */
}
"""
MAIN_CSS = ct.read(ct.MAIN)


def errors(sets, main=""):
    return ct.companion_errors(sets_text=THEME_CSS + sets, main_text=MAIN_CSS + main)


class RealFilesTest(unittest.TestCase):
    def test_the_generated_file_is_up_to_date(self):
        self.assertEqual(ct.read(ct.OUT), ct.build())

    def test_the_companions_match_their_tokens(self):
        self.assertEqual([], ct.companion_errors())

    def test_the_real_sets_are_on_the_root_in_both_modes(self):
        errors = []
        keys = {tuple(key) for role, scopes, _, _ in ct.read_sheet(REAL_THEME_CSS, "theme.css", errors)
                if role == "set" for key in scopes or []}
        self.assertEqual([], errors)
        self.assertEqual({("spring", None), ("spring", "dark"), ("autumn", None), ("autumn", "dark")}, keys)

    def test_the_fixtures_base_has_no_colour_set(self):
        errors = []
        self.assertEqual([], [r for r in ct.read_sheet(THEME_CSS, "theme.css", errors) if r[0] == "set"])
        self.assertEqual([], errors)

    def test_the_image_greys_links_read_root_companions(self):
        # master's light-only rule with rgb() literals, which a colour set couldn't override
        old = ct.read(ct.THEME) + """
[data-bs-theme=light] body.gallery, [data-bs-theme=light] .large-side {
    --bs-link-color-rgb: 48, 86, 169; /* = --color-progressive--hover */
}"""
        found = ct.companion_errors(theme_text=old)
        self.assertEqual(1, len(found), found)
        self.assertIn("hard-coded below the root", found[0])


class ColourSetTest(unittest.TestCase):
    def test_a_set_with_its_companions_passes(self):
        self.assertEqual([], errors(SPRING))

    def test_a_wrong_companion_is_named_with_its_set_and_mode(self):
        found = errors(SPRING.replace("--bs-link-color-rgb: 179, 214, 90;", "--bs-link-color-rgb: 179, 214, 91;"))
        self.assertEqual(["--bs-link-color-rgb in ':root[data-wlx-style=spring][data-bs-theme=dark]' "
                          "(spring, dark): 179, 214, 91, but --color-progressive is 179, 214, 90"], found)

    def test_a_companion_left_at_codexs_value_fails(self):
        # the set changes the link colour, not its companion: Codex's 51, 102, 204 would stay
        found = errors(SPRING.replace("    --bs-link-color-rgb: 60, 112, 0; /* = --color-progressive */\n", ""))
        self.assertEqual(1, len(found), found)
        self.assertIn("(spring, light): 51, 102, 204, but --color-progressive is 60, 112, 0", found[0])
        self.assertIn("the set's rules need their own --bs-link-color-rgb", found[0])

    def test_the_sets_rules_for_both_modes_apply_in_dark(self):
        # Spring's fill is the same in dark: its --bs-primary-rgb from the rules for both modes
        # holds there, over Codex's dark one; a dark fill of its own needs a dark companion
        self.assertEqual([], errors(SPRING))
        dark_fill = SPRING.replace("--color-progressive: #b3d65a;",
                                   "--color-progressive: #b3d65a;\n    --background-color-progressive: #7e5e46;")
        found = errors(dark_fill)
        self.assertEqual(1, len(found), found)
        self.assertIn("--bs-primary-rgb in ':root[data-wlx-style=spring]' (spring, dark): 60, 112, 0, "
                      "but --background-color-progressive is 126, 94, 70", found[0])

    def test_a_token_by_var_resolves_through_the_set(self):
        by_var = SPRING.replace("--background-color-progressive: #3c7000;",
                                "--background-color-progressive: var( --color-progressive );")
        self.assertEqual(["--bs-primary-rgb in ':root[data-wlx-style=spring]' (spring, dark): 60, 112, 0, "
                          "but --background-color-progressive is 179, 214, 90"], errors(by_var))

    def test_a_companion_without_its_token_fails(self):
        found = errors(SPRING.replace("47, 89, 0; /* = --color-progressive--hover */\n    --wlx-link-on",
                                      "47, 89, 0;\n    --wlx-link-on"))
        self.assertEqual(["--bs-link-hover-color-rgb in ':root[data-wlx-style=spring]' names no token "
                          "(/* = --token */)"], found)

    def test_a_companion_below_the_root_must_be_a_var(self):
        found = errors(SPRING + """
:root[data-wlx-style=spring] body.gallery { --bs-link-color-rgb: 47, 89, 0; /* = --color-progressive--hover */ }
""")
        self.assertEqual(1, len(found), found)
        self.assertIn("':root[data-wlx-style=spring] body.gallery': hard-coded below the root", found[0])
        self.assertEqual([], errors(SPRING + """
:root[data-wlx-style=spring] .large-side { --bs-link-color-rgb: var(--wlx-link-on-image-rgb); }
"""))

    def test_a_var_below_the_root_must_name_a_root_companion(self):
        found = errors(SPRING + """
:root[data-wlx-style=spring] .large-side { --bs-link-color-rgb: var(--wlx-link-on-imgae-rgb); }
""")
        self.assertEqual(["theme.css: --bs-link-color-rgb in ':root[data-wlx-style=spring] .large-side': --wlx-link-on-imgae-rgb "
                          "is not a companion on the root in every mode and colour set"], found)

    def test_two_sets_are_checked_apart(self):
        # a copy of Spring as "autumn" with one wrong companion: only autumn's two modes fail
        autumn = SPRING.replace("spring", "autumn").replace("--bs-primary-rgb: 60, 112, 0;", "--bs-primary-rgb: 60, 112, 1;")
        found = errors(SPRING + autumn)
        self.assertEqual(["(autumn, light)", "(autumn, dark)"], [e[e.index("("):e.index(")") + 1] for e in found])

    def test_comments_and_at_rules(self):
        commented = SPRING.replace("--bs-primary-rgb: 60, 112, 0;",
                                   "/* { --bs-primary-rgb: 1, 2, 3; } */ --bs-primary-rgb: 60, 112, 0;")
        self.assertEqual([], errors(commented))
        found = errors(SPRING + "@media print { :root[data-wlx-style=spring] { --bs-primary-rgb: 60, 112, 0; } }")
        self.assertEqual(["--bs-primary-rgb in ':root[data-wlx-style=spring]': a companion inside an at-rule"], found)

    def test_theme_css_rules_without_a_set_are_not_companions(self):
        # the danger family's --bs-danger-rgb names no Codex token, and is not checked
        self.assertIn("--bs-danger-rgb", THEME_CSS)
        self.assertEqual([], errors(""))


class RootSelectorTest(unittest.TestCase):
    def test_a_set_on_the_root_needs_root_in_front(self):
        found = errors(SPRING.replace(":root[data-wlx-style=spring][data-bs-theme=dark]",
                                      "[data-wlx-style=spring][data-bs-theme=dark]"))
        self.assertIn("'[data-wlx-style=spring][data-bs-theme=dark]' names a colour set without :root in front "
                      "(:root[data-wlx-style=<set>])", found)

    def test_a_selector_with_a_space_is_part_of_the_page(self):
        # the dark rule written with a descendant space: no longer the root, so its numbers fail
        found = errors(SPRING.replace(":root[data-wlx-style=spring][data-bs-theme=dark]",
                                      ":root[data-wlx-style=spring] [data-bs-theme=dark]"))
        self.assertIn("theme.css: --bs-link-color-rgb in ':root[data-wlx-style=spring] [data-bs-theme=dark]': "
                      "hard-coded below the root, where a colour set can't override it; set a companion on the root "
                      "and read it with var()", found)

    def test_an_unknown_mode_is_named(self):
        found = errors(SPRING.replace("[data-bs-theme=dark]", "[data-bs-theme=dim]"))
        self.assertIn("':root[data-wlx-style=spring][data-bs-theme=dim]' names the mode dim", found)

    def test_a_var_cycle_is_an_error_not_a_crash(self):
        cycle = SPRING.replace("--color-progressive: #b3d65a;", "--color-progressive: var(--color-progressive--hover);") \
            .replace("--color-progressive--hover: #c9e38a;", "--color-progressive--hover: var(--color-progressive);")
        found = errors(cycle)
        self.assertTrue(found)
        self.assertTrue(all("(spring, dark)" in e and "a var() cycle" in e for e in found), found)


class OtherRulesTest(unittest.TestCase):
    """main.css and theme.css's rules naming no set: Codex's companions only read there."""

    def test_a_codex_companion_hard_coded_in_main_css_fails(self):
        found = errors("", main=".large-side { --bs-link-color-rgb: 1, 2, 3; }")
        self.assertEqual(["main.css: --bs-link-color-rgb in '.large-side': hard-coded below the root, where a colour "
                          "set can't override it; set a companion on the root and read it with var()"], found)

    def test_a_codex_companion_hard_coded_below_the_root_in_theme_css_fails(self):
        found = errors(".large-side { --bs-link-color-rgb: 1, 2, 3; }")
        self.assertEqual(["theme.css: --bs-link-color-rgb in '.large-side': hard-coded below the root, where a colour "
                          "set can't override it; set a companion on the root and read it with var()"], found)

    def test_a_codex_companion_on_the_root_outside_codex_theme_fails(self):
        expected = ("theme.css: --bs-link-color-rgb in '[data-bs-theme=dark]': a Codex companion is set on the root "
                    "only in codex-theme.css and the colour sets' rules")
        self.assertEqual([expected], errors("[data-bs-theme=dark] { --bs-link-color-rgb: 1, 2, 3; }"))
        # even with the right value, and in main.css
        self.assertEqual([expected.replace("theme.css:", "main.css:")],
                         errors("", main="[data-bs-theme=dark] { --bs-link-color-rgb: 136, 163, 232; }"))

    def test_a_codex_companion_read_by_var_passes(self):
        self.assertEqual([], errors("", main=".wlx-image-panel { --bs-link-color-rgb: var(--wlx-link-on-image-rgb); }"))
        found = errors("", main=".wlx-image-panel { --bs-link-color-rgb: var(--wlx-link-on-imgae-rgb); }")
        self.assertEqual(["main.css: --bs-link-color-rgb in '.wlx-image-panel': --wlx-link-on-imgae-rgb is not a "
                          "companion on the root in every mode and colour set"], found)

    def test_other_rgb_variables_are_not_checked(self):
        self.assertEqual([], errors(".btn-x { --bs-btn-focus-shadow-rgb: 1, 2, 3; }",
                                    main=":root { --bs-danger-rgb: 1, 2, 3; }"))


if __name__ == "__main__":
    unittest.main()
