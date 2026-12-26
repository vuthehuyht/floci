package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftSqlLexing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Rewrites Redshift date syntax that PostgreSQL cannot parse directly:
 * <ul>
 *   <li>Bare datepart keywords in {@code DATEADD(day, 1, ts)} and {@code DATEDIFF(day, a, b)}
 *       become lowercase single-quoted string literals so {@code pg_catalog.dateadd} and
 *       {@code pg_catalog.datediff} can resolve them.</li>
 *   <li>Bare {@code SYSDATE} becomes {@code pg_catalog.sysdate()} (or {@code sysdate()} when
 *       already qualified with {@code pg_catalog.}).</li>
 * </ul>
 * String literals, escape strings, dollar-quoted strings, line/block comments (including nested
 * block comments), quoted identifiers, qualified column reads, parameter references, declarations,
 * and implicit aliases are left untouched.
 */
public final class RedshiftDateSqlRewriter {

    public static final Set<String> SUPPORTED_DATEPART_WORDS = Set.of(
            "millennium", "millennia", "mil", "mils",
            "century", "centuries", "c", "cent", "cents",
            "decade", "decades", "dec", "decs",
            "year", "years", "y", "yr", "yrs",
            "quarter", "quarters", "qtr", "qtrs",
            "month", "months", "mon", "mons",
            "week", "weeks", "w",
            "day", "days", "d",
            "hour", "hours", "h", "hr", "hrs",
            "minute", "minutes", "m", "min", "mins",
            "second", "seconds", "s", "sec", "secs",
            "millisecond", "milliseconds", "ms", "msec", "msecs", "msecond", "mseconds",
            "millisec", "millisecs", "millisecon",
            "microsecond", "microseconds", "microsec", "microsecs", "usecond", "useconds",
            "us", "usec", "usecs"
    );

    // EXTRACT / DATE_PART-only dateparts so DATEADD/DATEDIFF report unsupported datepart instead of missing column.
    private static final Set<String> EXTRACT_ONLY_DATEPART_WORDS = Set.of(
            "epoch", "dayofweek", "dow", "dw", "weekday",
            "dayofyear", "doy", "dy", "yearday",
            "timezone", "timezone_hour", "timezone_minute"
    );

    private static final Set<String> NON_ALIAS_CLAUSE_KEYWORDS = Set.of(
            "where", "group", "having", "order", "limit", "offset", "fetch",
            "union", "intersect", "except", "join", "inner", "left", "right",
            "full", "cross", "natural", "on", "using", "set", "values",
            "returning", "into", "for", "window", "qualify"
    );

    private static final Set<String> DECLARATION_PREV_KEYWORDS = Set.of(
            "as", "column", "table", "view", "schema", "index", "sequence", "database",
            "function", "procedure", "constraint", "trigger", "type", "domain", "role",
            "user", "drop", "rename", "with", "recursive", "into", "join"
    );

    private static final Set<String> EXPRESSION_LEADING_KEYWORDS = Set.of(
            "select", "distinct", "all", "where", "and", "or", "not",
            "case", "when", "then", "else", "having", "on", "return", "returning",
            "values", "default", "in", "between", "symmetric", "asymmetric", "is",
            "like", "ilike", "similar",
            "to", "by", "over", "filter", "limit", "offset", "fetch",
            "except", "intersect", "union", "set", "using", "at", "zone",
            "collate", "escape", "any", "some", "array", "row",
            "cast", "extract", "trim", "substring", "overlay", "position",
            "greatest", "least", "coalesce", "nullif", "check"
    );

    private static final Set<String> FROM_EXPRESSION_FUNCTIONS = Set.of(
            "extract", "trim", "substring"
    );

    private static final Set<String> INSERT_QUERY_STARTERS = Set.of(
            "select", "values", "with"
    );

    private static final Set<String> CREATE_TABLE_MODIFIERS = Set.of(
            "global", "local", "temp", "temporary", "unlogged"
    );

    private enum Kind {
        WORD,
        QUOTED_IDENT,
        STRING,
        NUMBER,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        COMMA,
        DOT,
        SEMICOLON,
        COLON,
        EQUALS,
        OP
    }

    private record Token(Kind kind, int start, int end, String text) {
        String lower() {
            return text.toLowerCase(Locale.ROOT);
        }

        boolean isWord(String expectedLower) {
            return kind == Kind.WORD && text.equalsIgnoreCase(expectedLower);
        }
    }

    private record Replacement(int start, int end, String text) {
    }

    private RedshiftDateSqlRewriter() {
    }

    static String rewrite(String sql) {
        if (sql == null || sql.isEmpty() || !mightContainDateSyntax(sql)) {
            return sql;
        }

        List<Token> tokens = tokenize(sql);
        List<Replacement> replacements = new ArrayList<>();

        int depth = 0;
        boolean inInsertInto = false;
        boolean sawInsertTableName = false;
        Deque<Integer> colNameListDepths = new ArrayDeque<>();
        Deque<Boolean> fromExprParenStack = new ArrayDeque<>();

        boolean inCreateTable = false;
        boolean sawCreate = false;
        boolean inUpdate = false;
        boolean inUpdateSet = false;
        boolean sawRename = false;

        int stmtEnd = findStatementEnd(tokens, 0);
        boolean pgCatalogTableAlias = hasPgCatalogTableAlias(tokens, 0, stmtEnd);

        for (int i = 0; i < tokens.size(); i++) {
            Token tok = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;
            Token prev2 = i > 1 ? tokens.get(i - 2) : null;
            Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;

            if (tok.kind == Kind.SEMICOLON) {
                depth = 0;
                inInsertInto = false;
                sawInsertTableName = false;
                colNameListDepths.clear();
                fromExprParenStack.clear();
                inCreateTable = false;
                sawCreate = false;
                inUpdate = false;
                inUpdateSet = false;
                sawRename = false;
                stmtEnd = findStatementEnd(tokens, i + 1);
                pgCatalogTableAlias = hasPgCatalogTableAlias(tokens, i + 1, stmtEnd);
                continue;
            }

            if (tok.kind == Kind.LPAREN) {
                boolean isInsertColList = inInsertInto && sawInsertTableName && depth == 0
                        && next != null && next.kind != Kind.LPAREN
                        && !(next.kind == Kind.WORD && INSERT_QUERY_STARTERS.contains(next.lower()));
                boolean isUsingColList = prev != null && prev.isWord("using");
                boolean isOnConflictColList = prev != null && prev.isWord("conflict")
                        && prev2 != null && prev2.isWord("on");
                boolean isUpdateTupleTarget = inUpdateSet && depth == 0
                        && prev != null && (prev.isWord("set") || prev.kind == Kind.COMMA);
                if (isInsertColList) {
                    inInsertInto = false;
                }
                depth++;
                if (isInsertColList || isUsingColList || isOnConflictColList || isUpdateTupleTarget) {
                    colNameListDepths.push(depth);
                }
                fromExprParenStack.push(prev != null && prev.kind == Kind.WORD
                        && FROM_EXPRESSION_FUNCTIONS.contains(prev.lower()));
                continue;
            }

            if (tok.kind == Kind.RPAREN) {
                if (!colNameListDepths.isEmpty() && colNameListDepths.peek() == depth) {
                    colNameListDepths.pop();
                }
                if (!fromExprParenStack.isEmpty()) {
                    fromExprParenStack.pop();
                }
                if (depth > 0) {
                    depth--;
                }
                continue;
            }

            if (depth == 0 && tok.kind == Kind.WORD) {
                String lower = tok.lower();
                if (lower.equals("insert")) {
                    inInsertInto = false;
                    sawInsertTableName = false;
                } else if (lower.equals("into") && prev != null && prev.isWord("insert")) {
                    inInsertInto = true;
                    sawInsertTableName = false;
                } else if (inInsertInto) {
                    if (lower.equals("values") || lower.equals("select") || lower.equals("default")) {
                        inInsertInto = false;
                        sawInsertTableName = false;
                    } else if (!lower.equals("only") && prev != null && prev.kind != Kind.DOT) {
                        sawInsertTableName = true;
                    }
                }

                if (lower.equals("create")) {
                    sawCreate = true;
                    inCreateTable = false;
                } else if (sawCreate && lower.equals("table")) {
                    inCreateTable = true;
                    sawCreate = false;
                } else if (sawCreate && !CREATE_TABLE_MODIFIERS.contains(lower)) {
                    sawCreate = false;
                } else if (inCreateTable && lower.equals("as")) {
                    inCreateTable = false;
                }

                if (lower.equals("update")
                        && (prev == null || prev.kind == Kind.SEMICOLON || prev.kind == Kind.RPAREN
                                || prev.isWord("do"))) {
                    inUpdate = true;
                    inUpdateSet = false;
                } else if (inUpdate && lower.equals("set")) {
                    inUpdateSet = true;
                } else if (inUpdateSet && (lower.equals("where") || lower.equals("from") || lower.equals("returning"))) {
                    inUpdateSet = false;
                    inUpdate = false;
                }

                if (lower.equals("rename")) {
                    sawRename = true;
                }
            } else if (depth == 0 && inInsertInto && (tok.kind == Kind.QUOTED_IDENT)) {
                if (prev != null && prev.kind != Kind.DOT) {
                    sawInsertTableName = true;
                }
            }

            if (tok.kind != Kind.WORD) {
                continue;
            }

            String lower = tok.lower();
            if (lower.equals("dateadd") || lower.equals("datediff")) {
                maybeRewriteDateFunction(tokens, i, replacements);
            } else if (lower.equals("sysdate")) {
                boolean skipRenameTarget = sawRename && prev != null && prev.isWord("to");
                if (!skipRenameTarget) {
                    boolean inFromExpr = Boolean.TRUE.equals(fromExprParenStack.peek());
                    maybeRewriteSysdate(tokens, i, depth, !colNameListDepths.isEmpty(), inFromExpr,
                            inCreateTable, inUpdateSet, pgCatalogTableAlias, replacements);
                }
            }
        }

        if (replacements.isEmpty()) {
            return sql;
        }
        return applyReplacements(sql, replacements);
    }

    private static void maybeRewriteDateFunction(List<Token> tokens, int i, List<Replacement> replacements) {
        if (i + 3 >= tokens.size()) {
            return;
        }
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        if (prev != null) {
            if (prev.kind == Kind.DOT && !isPgCatalogQualified(tokens, i)) {
                return;
            }
            if (prev.isWord("function") || prev.isWord("procedure")) {
                return;
            }
        }
        Token open = tokens.get(i + 1);
        Token part = tokens.get(i + 2);
        Token comma = tokens.get(i + 3);
        if (open.kind == Kind.LPAREN
                && part.kind == Kind.WORD
                && comma.kind == Kind.COMMA
                && (SUPPORTED_DATEPART_WORDS.contains(part.lower())
                        || EXTRACT_ONLY_DATEPART_WORDS.contains(part.lower()))) {
            replacements.add(new Replacement(part.start, part.end, "'" + part.lower() + "'"));
        }
    }

    private static void maybeRewriteSysdate(
            List<Token> tokens,
            int i,
            int depth,
            boolean inColNameList,
            boolean inFromExpr,
            boolean inCreateTable,
            boolean inUpdateSet,
            boolean pgCatalogTableAlias,
            List<Replacement> replacements) {
        Token tok = tokens.get(i);
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        Token prev2 = i > 1 ? tokens.get(i - 2) : null;
        Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;

        if (next != null && (next.kind == Kind.LPAREN || next.kind == Kind.DOT)) {
            return;
        }
        if (inColNameList) {
            return;
        }

        boolean pgCatalogQualified = !pgCatalogTableAlias
                && prev != null && prev.kind == Kind.DOT && isPgCatalogQualified(tokens, i);
        if (prev != null) {
            if (prev.kind == Kind.COLON || (prev.kind == Kind.OP && prev.text.equals("::"))) {
                return;
            }
            if (prev.kind == Kind.DOT && !pgCatalogQualified) {
                return;
            }
        }

        if (inUpdateSet && depth == 0 && next != null && next.kind == Kind.EQUALS
                && prev != null && (prev.isWord("set") || prev.kind == Kind.COMMA)) {
            return;
        }

        if (inCreateTable && depth == 1 && prev != null
                && (prev.kind == Kind.LPAREN || prev.kind == Kind.COMMA)
                && next != null && (next.kind == Kind.WORD || next.kind == Kind.QUOTED_IDENT)) {
            return;
        }

        if (prev != null) {
            if (prev.isWord("from")) {
                boolean allowedFromExpr = inFromExpr || (prev2 != null && prev2.isWord("distinct"));
                if (!allowedFromExpr) {
                    return;
                }
            } else {
                if (prev.kind == Kind.WORD && DECLARATION_PREV_KEYWORDS.contains(prev.lower())) {
                    return;
                }
                // CTE name following a comma: , sysdate AS (...)
                if (prev.kind == Kind.COMMA && next != null && next.isWord("as")
                        && i + 2 < tokens.size() && tokens.get(i + 2).kind == Kind.LPAREN) {
                    return;
                }
                // Implicit column or table alias.
                if (prev.kind == Kind.RPAREN
                        || prev.kind == Kind.RBRACKET
                        || prev.kind == Kind.STRING
                        || prev.kind == Kind.NUMBER
                        || prev.kind == Kind.QUOTED_IDENT) {
                    return;
                }
                if (prev.kind == Kind.WORD && !EXPRESSION_LEADING_KEYWORDS.contains(prev.lower())) {
                    return;
                }
            }
        }

        String replacement = pgCatalogQualified ? "sysdate()" : "pg_catalog.sysdate()";
        replacements.add(new Replacement(tok.start, tok.end, replacement));
    }

    private static boolean isPgCatalogQualified(List<Token> tokens, int i) {
        if (i < 2) {
            return false;
        }
        Token dot = tokens.get(i - 1);
        Token schema = tokens.get(i - 2);
        if (dot.kind != Kind.DOT || !schema.isWord("pg_catalog")) {
            return false;
        }
        return i < 3 || tokens.get(i - 3).kind != Kind.DOT;
    }

    private static int findStatementEnd(List<Token> tokens, int start) {
        for (int i = start; i < tokens.size(); i++) {
            if (tokens.get(i).kind == Kind.SEMICOLON) {
                return i;
            }
        }
        return tokens.size();
    }

    private static boolean hasPgCatalogTableAlias(List<Token> tokens, int start, int end) {
        for (int i = start; i < end; i++) {
            Token tok = tokens.get(i);
            if (tok.isWord("as") && i + 1 < end && tokens.get(i + 1).isWord("pg_catalog")) {
                return true;
            }
            if ((tok.isWord("from") || tok.isWord("join")) && i + 1 < end) {
                int cursor = i + 1;
                if (tokens.get(cursor).isWord("only")) {
                    cursor++;
                }
                if (cursor < end && isIdentToken(tokens.get(cursor))) {
                    cursor++;
                    while (cursor + 1 < end && tokens.get(cursor).kind == Kind.DOT
                            && isIdentToken(tokens.get(cursor + 1))) {
                        cursor += 2;
                    }
                    if (cursor < end && tokens.get(cursor).isWord("pg_catalog")
                            && !NON_ALIAS_CLAUSE_KEYWORDS.contains(tokens.get(cursor).lower())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isIdentToken(Token tok) {
        return tok.kind == Kind.WORD || tok.kind == Kind.QUOTED_IDENT;
    }

    private static boolean mightContainDateSyntax(String sql) {
        return containsIgnoreCase(sql, "dateadd")
                || containsIgnoreCase(sql, "datediff")
                || containsIgnoreCase(sql, "sysdate");
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        int max = haystack.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, needle.length())) {
                return true;
            }
        }
        return false;
    }

    private static String applyReplacements(String sql, List<Replacement> replacements) {
        StringBuilder sb = new StringBuilder(sql.length() + replacements.size() * 12);
        int cursor = 0;
        for (Replacement r : replacements) {
            sb.append(sql, cursor, r.start);
            sb.append(r.text);
            cursor = r.end;
        }
        sb.append(sql, cursor, sql.length());
        return sb.toString();
    }

    private static List<Token> tokenize(String sql) {
        List<Token> tokens = new ArrayList<>();
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int newline = sql.indexOf('\n', i + 2);
                i = newline < 0 ? len : newline + 1;
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i);
                continue;
            }
            if ((c == 'E' || c == 'e')
                    && i + 1 < len && sql.charAt(i + 1) == '\''
                    && (i == 0 || !isIdentPart(sql.charAt(i - 1)))) {
                int end = skipSingleQuoted(sql, i + 1, true);
                tokens.add(new Token(Kind.STRING, i, end, sql.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '\'') {
                int end = skipSingleQuoted(sql, i, false);
                tokens.add(new Token(Kind.STRING, i, end, sql.substring(i, end)));
                i = end;
                continue;
            }
            if (c == '$') {
                int end = skipDollarQuoted(sql, i);
                if (end > i) {
                    tokens.add(new Token(Kind.STRING, i, end, sql.substring(i, end)));
                    i = end;
                    continue;
                }
            }
            if (c == '"') {
                int end = skipDoubleQuoted(sql, i);
                tokens.add(new Token(Kind.QUOTED_IDENT, i, end, sql.substring(i, end)));
                i = end;
                continue;
            }
            if (isIdentStart(c)) {
                int end = i + 1;
                while (end < len && isIdentPart(sql.charAt(end))) {
                    end++;
                }
                tokens.add(new Token(Kind.WORD, i, end, sql.substring(i, end)));
                i = end;
                continue;
            }
            if (Character.isDigit(c)) {
                int end = i + 1;
                while (end < len && (Character.isDigit(sql.charAt(end)) || sql.charAt(end) == '.')) {
                    end++;
                }
                tokens.add(new Token(Kind.NUMBER, i, end, sql.substring(i, end)));
                i = end;
                continue;
            }
            if (i + 1 < len) {
                String two = sql.substring(i, i + 2);
                if (two.equals("::") || two.equals(":=") || two.equals("<>") || two.equals("!=")
                        || two.equals("<=") || two.equals(">=") || two.equals("||")) {
                    tokens.add(new Token(Kind.OP, i, i + 2, two));
                    i += 2;
                    continue;
                }
            }
            Kind kind = switch (c) {
                case '(' -> Kind.LPAREN;
                case ')' -> Kind.RPAREN;
                case '[' -> Kind.LBRACKET;
                case ']' -> Kind.RBRACKET;
                case ',' -> Kind.COMMA;
                case '.' -> Kind.DOT;
                case ';' -> Kind.SEMICOLON;
                case ':' -> Kind.COLON;
                case '=' -> Kind.EQUALS;
                default -> Kind.OP;
            };
            tokens.add(new Token(kind, i, i + 1, sql.substring(i, i + 1)));
            i++;
        }
        return tokens;
    }

    private static int skipBlockComment(String sql, int start) {
        int end = RedshiftSqlLexing.skipBlockComment(sql, start);
        return end < 0 ? sql.length() : end;
    }

    private static int skipSingleQuoted(String sql, int start, boolean escapeString) {
        return RedshiftSqlLexing.skipQuoted(sql, start, '\'', escapeString);
    }

    private static int skipDoubleQuoted(String sql, int start) {
        return RedshiftSqlLexing.skipQuoted(sql, start, '"', false);
    }

    private static int skipDollarQuoted(String sql, int start) {
        String tag = RedshiftSqlLexing.dollarDelimiter(sql, start);
        if (tag == null) {
            return start;
        }
        int close = sql.indexOf(tag, start + tag.length());
        return close < 0 ? sql.length() : close + tag.length();
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c >= 0x80;
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9') || c == '$';
    }
}
