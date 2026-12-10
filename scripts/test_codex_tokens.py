"""Tests of scripts/codex-tokens.py: the generated file and the rgb() companions of the real
stylesheets, and the colour sets' rules (docs/plans/2026-12-10-contest-themes.md) on fixtures
appended to the real theme.css's text here, never written to a file."""
import importlib.util
import os
import unittest

_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "codex-tokens.py")
_spec = importlib.util.spec_from_file_location("codex_tokens", _path)
ct = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ct)

THEME_CSS = ct.read(ct.SETS)

# Spring of the plan's Palettes table: its own rules for both modes and for dark
SPRING = """
:root[data-wlx-style=spring] {
    --color-progressive: #3c7000;
    --color-progressive--hover: #2f5900;
    --color-progressive--active: #224000;
    --background-color-progressive: #3c7000;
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
    --bs-link-color-rgb: 179, 214, 90; /* = --color-progressive */
    --bs-link-hover-color-rgb: 201, 227, 138; /* = --color-progressive--hover */
    --wlx-link-on-image-rgb: 179, 214, 90; /* = --color-progressive */
    --wlx-link-hover-on-image-rgb: 201, 227, 138; /* = --color-progressive--hover */
}
"""


def errors(sets):
    return ct.companion_errors(sets_text=THEME_CSS + sets)


class RealFilesTest(unittest.TestCase):
    def test_the_generated_file_is_up_to_date(self):
        self.assertEqual(ct.read(ct.OUT), ct.build())

    def test_the_companions_match_their_tokens(self):
        self.assertEqual([], ct.companion_errors())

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
[data-wlx-style=spring] body.gallery { --bs-link-color-rgb: 47, 89, 0; /* = --color-progressive--hover */ }
""")
        self.assertEqual(1, len(found), found)
        self.assertIn("'[data-wlx-style=spring] body.gallery': hard-coded below the root", found[0])
        self.assertEqual([], errors(SPRING + """
[data-wlx-style=spring] .large-side { --bs-link-color-rgb: var(--wlx-link-on-image-rgb); }
"""))

    def test_a_var_below_the_root_must_name_a_root_companion(self):
        found = errors(SPRING + """
[data-wlx-style=spring] .large-side { --bs-link-color-rgb: var(--wlx-link-on-imgae-rgb); }
""")
        self.assertEqual(["--bs-link-color-rgb in '[data-wlx-style=spring] .large-side': --wlx-link-on-imgae-rgb "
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


if __name__ == "__main__":
    unittest.main()
