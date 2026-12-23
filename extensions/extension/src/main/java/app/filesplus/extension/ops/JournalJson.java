package app.filesplus.extension.ops;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON for the journal, available to both Android and the host JVM. */
final class JournalJson {
    private JournalJson() {}

    static String encode(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value) {
        if (value instanceof String) {
            out.append('"');
            for (int i = 0; i < ((String) value).length(); i++) {
                char c = ((String) value).charAt(i);
                if (c == '"' || c == '\\') out.append('\\').append(c);
                else if (c < 32 || Character.isSurrogate(c)) {
                    out.append("\\u").append(Integer.toHexString(c | 0x10000).substring(1));
                } else out.append(c);
            }
            out.append('"');
        } else if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!first) out.append(',');
                first = false;
                write(out, entry.getKey());
                out.append(':');
                write(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof Iterable) {
            out.append('[');
            boolean first = true;
            for (Object item : (Iterable<?>) value) {
                if (!first) out.append(',');
                first = false;
                write(out, item);
            }
            out.append(']');
        } else {
            out.append(value);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> decode(String text) {
        Parser parser = new Parser(text);
        Object result = parser.value(0);
        parser.space();
        if (parser.at != text.length() || !(result instanceof Map)) throw new IllegalArgumentException("JSON object");
        return (Map<String, Object>) result;
    }

    private static final class Parser {
        final String text;
        int at;

        Parser(String text) { this.text = text; }

        void space() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        }

        boolean take(char wanted) {
            space();
            if (at == text.length() || text.charAt(at) != wanted) return false;
            at++;
            return true;
        }

        void require(char wanted) {
            if (!take(wanted)) throw new IllegalArgumentException("Expected " + wanted);
        }

        String string() {
            require('"');
            StringBuilder value = new StringBuilder();
            while (at < text.length()) {
                char c = text.charAt(at++);
                if (c == '"') return value.toString();
                if (c < 32) throw new IllegalArgumentException("Unescaped control character");
                if (c == '\\') {
                    c = text.charAt(at++);
                    switch (c) {
                        case '"': case '\\': case '/': break;
                        case 'b': c = '\b'; break;
                        case 'f': c = '\f'; break;
                        case 'n': c = '\n'; break;
                        case 'r': c = '\r'; break;
                        case 't': c = '\t'; break;
                        case 'u':
                            c = (char) Integer.parseInt(text.substring(at, at + 4), 16);
                            at += 4;
                            break;
                        default: throw new IllegalArgumentException("Invalid escape");
                    }
                }
                value.append(c);
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        Object value(int depth) {
            space();
            if (depth > 32 || at == text.length()) throw new IllegalArgumentException("Invalid JSON value");
            char first = text.charAt(at);
            if (first == '"') return string();
            if (take('{')) {
                Map<String, Object> map = new LinkedHashMap<>();
                if (!take('}')) {
                    do {
                        String key = string();
                        require(':');
                        map.put(key, value(depth + 1));
                    } while (take(','));
                    require('}');
                }
                return map;
            }
            if (take('[')) {
                List<Object> list = new ArrayList<>();
                if (!take(']')) {
                    do { list.add(value(depth + 1)); } while (take(','));
                    require(']');
                }
                return list;
            }
            for (String literal : new String[]{"true", "false", "null"}) {
                if (text.startsWith(literal, at)) {
                    at += literal.length();
                    return "null".equals(literal) ? null : Boolean.valueOf(literal);
                }
            }
            int start = at;
            while (at < text.length() && "-+0123456789.eE".indexOf(text.charAt(at)) >= 0) at++;
            String number = text.substring(start, at);
            if (number.indexOf('.') >= 0 || number.indexOf('e') >= 0 || number.indexOf('E') >= 0) {
                return Double.valueOf(number);
            }
            return Long.valueOf(number);
        }
    }
}
