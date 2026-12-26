package io.floci.aws.services.redshift;

/**
 * Shared PostgreSQL/Redshift lexing primitives for nested block comments, quoted strings or
 * identifiers, and dollar-quoted delimiters.
 */
public final class RedshiftSqlLexing {

    private RedshiftSqlLexing() {
    }

    /**
     * Skips a nested block comment starting at {@code start} ({@code /*}).
     *
     * @return index immediately after the closing {@code *&#47;}, or {@code -1} if unclosed
     */
    public static int skipBlockComment(String sql, int start) {
        int depth = 1;
        int i = start + 2;
        while (i < sql.length() && depth > 0) {
            if (sql.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (sql.startsWith("*/", i)) {
                depth--;
                i += 2;
            } else {
                i++;
            }
        }
        return depth == 0 ? i : -1;
    }

    /**
     * Skips a single- or double-quoted literal/identifier starting at {@code start}, handling
     * doubled quotes and optional backslash escapes.
     */
    public static int skipQuoted(String sql, int start, char quote, boolean escapes) {
        int i = start + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i++);
            if (escapes && c == '\\' && i < sql.length()) {
                i++;
            } else if (c == quote) {
                if (i >= sql.length() || sql.charAt(i) != quote) {
                    return i;
                }
                i++;
            }
        }
        return i;
    }

    /**
     * Reads a dollar-quote opening delimiter ({@code $$} or {@code $tag$}) at {@code start},
     * or returns {@code null} if {@code start} does not open one.
     */
    public static String dollarDelimiter(String sql, int start) {
        int i = start + 1;
        if (i < sql.length() && sql.charAt(i) == '$') {
            return "$$";
        }
        if (i >= sql.length() || !(Character.isLetter(sql.charAt(i)) || sql.charAt(i) == '_')) {
            return null;
        }
        while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            i++;
        }
        return i < sql.length() && sql.charAt(i) == '$' ? sql.substring(start, i + 1) : null;
    }
}
