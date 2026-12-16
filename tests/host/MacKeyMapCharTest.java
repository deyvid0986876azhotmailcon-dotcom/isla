// SPDX-License-Identifier: GPL-3.0-or-later
package local.isla.panel;

/** Tests for MacKeyMap.charKey: what key a committed character is typed with. */
public final class MacKeyMapCharTest {
    // ЙЦУКЕН in alphabetical order, and the QWERTY key each of its letters sits on.
    private static final String CYRILLIC = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя";
    private static final int[] USAGE = {
        0x09, 0x36, 0x07, 0x18, 0x0F, 0x17, 0x35, 0x33, 0x13, 0x05,   // а б в г д е ё ж з и
        0x14, 0x15, 0x0E, 0x19, 0x1C, 0x0D, 0x0A, 0x0B, 0x06, 0x11,   // й к л м н о п р с т
        0x08, 0x04, 0x2F, 0x1A, 0x1B, 0x0C, 0x12, 0x30, 0x16, 0x10,   // у ф х ц ч ш щ ъ ы ь
        0x34, 0x37, 0x1D,                                             // э ю я
    };

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void expect(char c, int usage, boolean shift) {
        int key = MacKeyMap.charKey(c);
        check(key != 0, "no key for '" + c + "'");
        check(MacKeyMap.charUsage(key) == usage,
                "usage of '" + c + "': expected 0x" + Integer.toHexString(usage)
                        + ", got 0x" + Integer.toHexString(MacKeyMap.charUsage(key)));
        check(MacKeyMap.charShifted(key) == shift,
                "shift of '" + c + "': expected " + shift + ", got " + MacKeyMap.charShifted(key));
    }

    private static void expectNone(char c) {
        check(MacKeyMap.charKey(c) == 0, "expected no key for '" + c + "'");
    }

    public static void main(String[] args) {
        check(CYRILLIC.length() == USAGE.length, "the two tables must be the same length");

        // Every letter of the Russian layout, lower and upper case.
        for (int i = 0; i < CYRILLIC.length(); i++) {
            char lower = CYRILLIC.charAt(i);
            char upper = Character.toUpperCase(lower);
            expect(lower, USAGE[i], false);
            expect(upper, USAGE[i], true);
        }
        check(Character.toUpperCase('ё') == 'Ё', "Ё must be the upper case of ё");
        expect('№', 0x20, true);

        // The Latin letters and digits keep their own keys.
        for (char c = 'a'; c <= 'z'; c++) expect(c, 0x04 + (c - 'a'), false);
        for (char c = 'A'; c <= 'Z'; c++) expect(c, 0x04 + (c - 'A'), true);
        for (char c = '1'; c <= '9'; c++) expect(c, 0x1E + (c - '1'), false);
        expect('0', 0x27, false);

        // The punctuation, unchanged from before the Russian layout.
        expect('!', 0x1E, true);
        expect('@', 0x1F, true);
        expect('#', 0x20, true);
        expect('$', 0x21, true);
        expect('%', 0x22, true);
        expect('^', 0x23, true);
        expect('&', 0x24, true);
        expect('*', 0x25, true);
        expect('(', 0x26, true);
        expect(')', 0x27, true);
        expect('-', 0x2D, false);
        expect('_', 0x2D, true);
        expect('=', 0x2E, false);
        expect('+', 0x2E, true);
        expect('[', 0x2F, false);
        expect('{', 0x2F, true);
        expect(']', 0x30, false);
        expect('}', 0x30, true);
        expect('\\', 0x31, false);
        expect('|', 0x31, true);
        expect(';', 0x33, false);
        expect(':', 0x33, true);
        expect('\'', 0x34, false);
        expect('"', 0x34, true);
        expect('`', 0x35, false);
        expect('~', 0x35, true);
        expect(',', 0x36, false);
        expect('<', 0x36, true);
        expect('.', 0x37, false);
        expect('>', 0x37, true);
        expect('/', 0x38, false);
        expect('?', 0x38, true);
        expect('\n', MacKeyMap.HID_RETURN, false);
        expect('\r', MacKeyMap.HID_RETURN, false);
        expect('\t', MacKeyMap.HID_TAB, false);
        expect(' ', MacKeyMap.HID_SPACE, false);

        // What no layout has a key for is left alone, not typed as something else.
        expectNone('中');
        expectNone('\uD83D');
        expectNone('\uDE00');
        expectNone('\u0000');

        System.out.println("MacKeyMapCharTest: passed");
    }
}