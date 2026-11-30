package com.querysmith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * What each $1 in a query is, read from the query's plan without values
 * (docs/DESIGN.md, M3).
 *
 * pg_stat_statements took the values out. To put real ones back, the tool has
 * to know what each $ is compared with, and the plan says. With VERBOSE,
 * every column is written with its table's alias, and every step that reads
 * a table names the table behind the alias:
 *
 * <pre>
 *   Seq Scan on public.support_tickets t
 *     Filter: (t.status = $1)              $1 is support_tickets.status
 * </pre>
 *
 * A $ is filled only where it is compared with = to a table's column,
 * everywhere it appears. Anything else cannot be filled, and the plan's own
 * text says where it is used, for the report. The one exception is a LIMIT
 * at the end of the query, which never shows in a plan.
 *
 * Postgres 17 and later print a subquery's result as (InitPlan 1).col1; 16
 * printed it as $0, $1, which this would mistake for the query's own.
 *
 * Tested by ParamFinderTest.
 */
final class ParamFinder {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ParamFinder() {}

    /** What one $ is. {@code number} is the 1 of $1. */
    sealed interface Param {
        int number();
    }

    /** Compared with = to this column, everywhere it appears. Names as created, without quotes. */
    record Column(int number, String schema, String table, String column) implements Param {}

    /** The LIMIT at the end of the query. */
    record Limit(int number) implements Param {}

    /**
     * Cannot be filled from the database.
     *
     * @param where where it is used: the plan's own line
     *              ("Filter: (lower(customers.email) = $1)"), or "OFFSET $2",
     *              or "not in the plan"
     */
    record CannotFill(int number, String where) implements Param {}

    /**
     * The query ready for SafeRun: each $n turned into ?, and the n of each
     * ? in the order they appear. "$2 ... $1 ... $2" gives "? ... ? ... ?"
     * and [2, 1, 2].
     */
    record Placeholders(String query, List<Integer> numbers) {}

    private record Table(String schema, String name) {}

    /** One line of the plan: the field it is in, and its text. */
    private record Use(String field, String text) {}

    // A name as the plan writes it: plain, or in double quotes when it has
    // capitals, spaces or the like, with a quote inside written twice.
    private static final String NAME = "(\"(?:[^\"]|\"\")+\"|[A-Za-z_][A-Za-z0-9_$]*)";

    // alias.column, or (alias.column)::text when the column is changed to
    // another type to be compared, as a varchar is.
    private static final String COLUMN = "(?:" + NAME + "\\." + NAME
            + "|\\(" + NAME + "\\." + NAME + "\\)::[A-Za-z_][A-Za-z0-9_ ]*?)";

    // Only a LIMIT followed by nothing, or by an OFFSET, is the query's own.
    private static final Pattern LAST_LIMIT = Pattern.compile(
            "(?:\\bOFFSET\\s+\\$\\d+\\s+)?\\bLIMIT\\s+\\$(\\d+)(?:\\s+OFFSET\\s+\\$\\d+)?\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE);

    /**
     * Every $ in the query, from $1 up, with what it is.
     *
     * @param query    as pg_stat_statements wrote it
     * @param planJson its plan from {@link SafeRun#genericPlanJson}
     */
    static List<Param> find(String query, String planJson) {
        Map<String, Table> tables = new HashMap<>();
        List<Use> uses = new ArrayList<>();
        JsonNode root = JSON.readTree(planJson);
        read(root.get(0).get("Plan"), tables, uses);

        boolean[] code = code(query);
        String bare = bare(query, code);
        Matcher last = LAST_LIMIT.matcher(bare);
        int lastLimit = last.find() ? Integer.parseInt(last.group(1)) : -1;

        List<Param> params = new ArrayList<>();
        for (int n : new TreeSet<>(numbers(query, code))) {
            params.add(param(n, tables, uses, bare, lastLimit));
        }
        return params;
    }

    private static Param param(int n, Map<String, Table> tables, List<Use> uses, String bare, int lastLimit) {
        Pattern dollar = Pattern.compile("\\$" + n + "(?![0-9])");
        Pattern left = Pattern.compile("\\(\\s*" + COLUMN + "\\s*=\\s*\\$" + n + "(?![0-9])\\s*\\)");
        Pattern right = Pattern.compile("\\(\\s*\\$" + n + "(?![0-9])\\s*=\\s*" + COLUMN + "\\s*\\)");

        Set<Column> columns = new LinkedHashSet<>();
        for (Use use : uses) {
            long times = dollar.matcher(use.text()).results().count();
            if (times == 0) {
                continue;
            }
            List<Column> compared = new ArrayList<>();
            compared.addAll(columns(n, left.matcher(use.text()), tables));
            compared.addAll(columns(n, right.matcher(use.text()), tables));
            // Used here in some other way too: in a function, a range, a
            // list, or compared with something that is not a table's column.
            if (compared.size() != times) {
                return new CannotFill(n, use.field() + ": " + use.text());
            }
            columns.addAll(compared);
        }

        if (columns.size() == 1) {
            return columns.iterator().next();
        }
        if (columns.size() > 1) {
            List<String> names = columns.stream().map(c -> c.table() + "." + c.column()).toList();
            return new CannotFill(n, "compared with " + String.join(" and ", names));
        }
        if (n == lastLimit) {
            return new Limit(n);
        }
        if (Pattern.compile("(?i)\\bOFFSET\\s+\\$" + n + "(?![0-9])").matcher(bare).find()) {
            return new CannotFill(n, "OFFSET $" + n);
        }
        if (Pattern.compile("(?i)\\bLIMIT\\s+\\$" + n + "(?![0-9])").matcher(bare).find()) {
            return new CannotFill(n, "LIMIT $" + n + ", inside the query rather than at its end");
        }
        return new CannotFill(n, "not in the plan");
    }

    // The columns named by each match, as long as the alias is a table read
    // by the plan. One that is not (a WITH query's result, a subquery) is
    // left out, so the counts no longer agree and the $ cannot be filled.
    private static List<Column> columns(int n, Matcher m, Map<String, Table> tables) {
        List<Column> found = new ArrayList<>();
        while (m.find()) {
            String alias = m.group(1) != null ? m.group(1) : m.group(3);
            String column = m.group(1) != null ? m.group(2) : m.group(4);
            Table table = tables.get(unquoted(alias));
            if (table != null) {
                found.add(new Column(n, table.schema(), table.name(), unquoted(column)));
            }
        }
        return found;
    }

    // Each step of the plan: the table it reads, if any, and every line of
    // text in it. Steps under it are in "Plans", subqueries included.
    private static void read(JsonNode step, Map<String, Table> tables, List<Use> uses) {
        if (step.has("Relation Name")) {
            String name = step.get("Relation Name").asString();
            String alias = step.has("Alias") ? step.get("Alias").asString() : name;
            tables.put(alias, new Table(step.get("Schema").asString(), name));
        }
        for (Map.Entry<String, JsonNode> field : step.properties()) {
            JsonNode value = field.getValue();
            if (field.getKey().equals("Plans")) {
                for (JsonNode child : value.values()) {
                    read(child, tables, uses);
                }
            } else if (value.isString()) {
                uses.add(new Use(field.getKey(), value.asString()));
            } else if (value.isArray()) {
                for (JsonNode item : value.values()) {
                    if (item.isString()) {
                        uses.add(new Use(field.getKey(), item.asString()));
                    }
                }
            }
        }
    }

    /**
     * The query with each $n turned into ?, for SafeRun. A ? already in it,
     * such as the JSON operator {@code doc ? 'key'}, is written ??, which
     * the driver sends on as a single ?. Text in quotes and comments is left
     * as it is.
     */
    static Placeholders placeholders(String query) {
        boolean[] code = code(query);
        StringBuilder out = new StringBuilder();
        List<Integer> numbers = new ArrayList<>();
        int i = 0;
        while (i < query.length()) {
            char c = query.charAt(i);
            int end = code[i] ? dollarEnd(query, i) : -1;
            if (end > 0) {
                numbers.add(Integer.parseInt(query.substring(i + 1, end)));
                out.append('?');
                i = end;
                continue;
            }
            out.append(code[i] && c == '?' ? "??" : String.valueOf(c));
            i++;
        }
        return new Placeholders(out.toString(), numbers);
    }

    private static List<Integer> numbers(String query, boolean[] code) {
        List<Integer> numbers = new ArrayList<>();
        for (int i = 0; i < query.length(); i++) {
            int end = code[i] ? dollarEnd(query, i) : -1;
            if (end > 0) {
                numbers.add(Integer.parseInt(query.substring(i + 1, end)));
                i = end - 1;
            }
        }
        return numbers;
    }

    // Where a $n starting at i ends, or -1 if there is none. A $ inside a
    // name (price$1) belongs to the name.
    private static int dollarEnd(String query, int i) {
        if (query.charAt(i) != '$' || (i > 0 && nameChar(query.charAt(i - 1)))) {
            return -1;
        }
        int end = i + 1;
        while (end < query.length() && Character.isDigit(query.charAt(end))) {
            end++;
        }
        return end > i + 1 ? end : -1;
    }

    // The query with its quotes and comments blanked out, so a LIMIT inside
    // a comment is not taken for the query's own.
    private static String bare(String query, boolean[] code) {
        char[] chars = query.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (!code[i]) {
                chars[i] = ' ';
            }
        }
        return new String(chars);
    }

    /**
     * For each character, whether it is SQL itself rather than inside quotes
     * or a comment: '...' strings (E'...' with backslashes), "..." names,
     * $tag$...$tag$ strings, -- and block comments, which can nest.
     */
    private static boolean[] code(String q) {
        boolean[] code = new boolean[q.length()];
        int i = 0;
        while (i < q.length()) {
            char c = q.charAt(i);
            int end;
            if (c == '\'') {
                boolean backslashes = i > 0 && (q.charAt(i - 1) == 'E' || q.charAt(i - 1) == 'e')
                        && (i < 2 || !nameChar(q.charAt(i - 2)));
                end = quoteEnd(q, i, '\'', backslashes);
            } else if (c == '"') {
                end = quoteEnd(q, i, '"', false);
            } else if (q.startsWith("--", i)) {
                int lineBreak = q.indexOf('\n', i);
                end = lineBreak < 0 ? q.length() : lineBreak;
            } else if (q.startsWith("/*", i)) {
                end = commentEnd(q, i);
            } else if (dollarTag(q, i) != null) {
                String tag = dollarTag(q, i);
                int close = q.indexOf(tag, i + tag.length());
                end = close < 0 ? q.length() : close + tag.length();
            } else {
                code[i] = true;
                end = i + 1;
            }
            i = end;
        }
        return code;
    }

    private static int quoteEnd(String q, int start, char quote, boolean backslashes) {
        int i = start + 1;
        while (i < q.length()) {
            char c = q.charAt(i);
            if (backslashes && c == '\\') {
                i += 2;
            } else if (c == quote && i + 1 < q.length() && q.charAt(i + 1) == quote) {
                i += 2;
            } else if (c == quote) {
                return i + 1;
            } else {
                i++;
            }
        }
        return q.length();
    }

    private static int commentEnd(String q, int start) {
        int depth = 0;
        int i = start;
        while (i < q.length()) {
            if (q.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (q.startsWith("*/", i)) {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return q.length();
    }

    // $$ or $tag$ at i opens a string; $1 does not, since a tag cannot
    // start with a digit.
    private static String dollarTag(String q, int i) {
        if (q.charAt(i) != '$' || (i > 0 && nameChar(q.charAt(i - 1)))) {
            return null;
        }
        int end = i + 1;
        if (end < q.length() && (Character.isLetter(q.charAt(end)) || q.charAt(end) == '_')) {
            while (end < q.length() && (Character.isLetterOrDigit(q.charAt(end)) || q.charAt(end) == '_')) {
                end++;
            }
        }
        return end < q.length() && q.charAt(end) == '$' ? q.substring(i, end + 1) : null;
    }

    private static boolean nameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /** "Status" becomes Status, with a doubled quote inside made single. */
    private static String unquoted(String name) {
        return name.startsWith("\"") ? name.substring(1, name.length() - 1).replace("\"\"", "\"") : name;
    }
}
