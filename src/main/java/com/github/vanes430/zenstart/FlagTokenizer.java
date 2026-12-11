package com.github.vanes430.zenstart;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a flags string on whitespace, honouring single/double quotes.
 * Double-quoted segments keep their content without the quotes; a backslash
 * escapes the next character inside double quotes.
 */
public final class FlagTokenizer {

    private FlagTokenizer() {
    }

    public static List<String> splitFlags(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isBlank()) {
            return List.of();
        }
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        boolean has = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escaped) {
                cur.append(c);
                escaped = false;
                has = true;
                continue;
            }
            if (inDouble && c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                has = true;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                has = true;
                continue;
            }
            if (!inSingle && !inDouble && Character.isWhitespace(c)) {
                if (has) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    has = false;
                }
                continue;
            }
            cur.append(c);
            has = true;
        }
        if (has) {
            out.add(cur.toString());
        }
        return List.copyOf(out);
    }
}
