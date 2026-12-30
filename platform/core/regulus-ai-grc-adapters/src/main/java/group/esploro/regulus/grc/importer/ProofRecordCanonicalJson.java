package group.esploro.regulus.grc.importer;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.json.JsonReadFeature;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Canonical JSON of a regulog proof record, byte for byte as regulog writes it: Python's
 * {@code json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)}.
 *
 * <p>The rules that differ from an ordinary JSON writer, and so are written out here:
 * object keys are sorted by code point (not UTF-16 unit); numbers keep their exact decimal
 * value (arbitrary-precision integers, floats laid out as Python's {@code repr(float)} with
 * {@code NaN}/{@code Infinity}/{{@code -Infinity}} as bare tokens); strings escape only
 * {@code "}, {@code \} and the control characters below U+0020, the latter as lowercase
 * {@code \\u00xx}, and leave non-ASCII as UTF-8.
 *
 * <p>Floats are laid out from the decimal value in the record, which is what regulog and mpl
 * wrote there (Python's {@code repr} on the way in, reproduced by mpl's writer), rather than
 * through a {@code double}: that keeps the shortest digits a record carries, including
 * {@code 5e-324}, without a float-to-string algorithm that could choose a different shortest
 * form. The known limit is the mirror image: a hand-written float that is not the shortest
 * form of its double (for example {@code 0.1000000000000000055511151231257827}) canonicalises
 * to the digits it carries, where Python would round-trip it to {@code 0.1}.
 */
final class ProofRecordCanonicalJson {

    private static final JsonFactory FACTORY = JsonFactory.builder()
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .build();

    private ProofRecordCanonicalJson() {
    }

    /**
     * The record's {@code record_sha256}: the lowercase hex SHA-256 of the UTF-8 canonical
     * JSON of the record without its top-level {@code record_sha256} field.
     */
    static String recordSha256(String recordJson) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(body(recordJson).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Canonical JSON of the record without its top-level {@code record_sha256} field, the
     * bytes the record hash is taken over.
     */
    static String body(String recordJson) throws IOException {
        try (JsonParser parser = FACTORY.createParser(recordJson)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IOException("expected a JSON object");
            }
            StringBuilder out = new StringBuilder();
            writeObject(parser, out, true);
            if (parser.nextToken() != null) {
                throw new IOException("trailing content after the record");
            }
            return out.toString();
        }
    }

    private static void writeObject(JsonParser parser, StringBuilder out, boolean topLevel)
            throws IOException {
        List<Map.Entry<String, String>> fields = new ArrayList<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.FIELD_NAME) {
                throw new IOException("expected a field name");
            }
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            if (topLevel && "record_sha256".equals(name)) {
                if (value == JsonToken.START_OBJECT || value == JsonToken.START_ARRAY) {
                    parser.skipChildren();
                }
                continue;
            }
            StringBuilder valueOut = new StringBuilder();
            writeValue(parser, valueOut);
            fields.add(Map.entry(name, valueOut.toString()));
        }
        fields.sort(Map.Entry.comparingByKey(ProofRecordCanonicalJson::compareCodePoints));
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, String> field : fields) {
            if (!first) {
                out.append(',');
            }
            first = false;
            writeString(out, field.getKey());
            out.append(':').append(field.getValue());
        }
        out.append('}');
    }

    private static void writeValue(JsonParser parser, StringBuilder out) throws IOException {
        JsonToken token = parser.currentToken();
        switch (token) {
            case START_OBJECT -> writeObject(parser, out, false);
            case START_ARRAY -> {
                out.append('[');
                boolean first = true;
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    writeValue(parser, out);
                }
                out.append(']');
            }
            case VALUE_STRING -> writeString(out, parser.getText());
            case VALUE_NUMBER_INT -> out.append(pythonInt(parser.getText()));
            case VALUE_NUMBER_FLOAT -> out.append(pythonFloat(parser.getText()));
            case VALUE_TRUE -> out.append("true");
            case VALUE_FALSE -> out.append("false");
            case VALUE_NULL -> out.append("null");
            default -> throw new IOException("unexpected token: " + token);
        }
    }

    /** Python writes the integer value: {@code json.loads("-0")} is the int 0, and dumps as 0. */
    private static String pythonInt(String lexeme) {
        return "-0".equals(lexeme) ? "0" : lexeme;
    }

    /**
     * A JSON float laid out as Python's {@code repr(float)}: {@code -4 < decpt <= 16} fixed,
     * otherwise scientific with a two-digit exponent, plus the bare {@code NaN},
     * {@code Infinity} and {@code -Infinity} tokens.
     */
    private static String pythonFloat(String lexeme) throws IOException {
        if ("NaN".equals(lexeme) || "Infinity".equals(lexeme) || "-Infinity".equals(lexeme)) {
            return lexeme;
        }
        BigDecimal value;
        try {
            value = new BigDecimal(lexeme);
        } catch (NumberFormatException e) {
            throw new IOException("invalid number: " + lexeme, e);
        }
        boolean negative = lexeme.startsWith("-");
        if (value.signum() == 0) {
            return negative ? "-0.0" : "0.0";
        }
        BigDecimal stripped = value.abs().stripTrailingZeros();
        String digits = stripped.unscaledValue().toString();
        int decpt = digits.length() - stripped.scale();
        StringBuilder out = new StringBuilder();
        if (negative) {
            out.append('-');
        }
        if (decpt <= -4 || decpt > 16) {
            out.append(digits.charAt(0));
            if (digits.length() > 1) {
                out.append('.').append(digits, 1, digits.length());
            }
            int exponent = decpt - 1;
            out.append('e').append(exponent < 0 ? '-' : '+');
            int abs = Math.abs(exponent);
            if (abs < 10) {
                out.append('0');
            }
            out.append(abs);
        } else if (decpt <= 0) {
            out.append("0.").append("0".repeat(-decpt)).append(digits);
        } else if (decpt >= digits.length()) {
            out.append(digits).append("0".repeat(decpt - digits.length())).append(".0");
        } else {
            out.append(digits, 0, decpt).append('.').append(digits, decpt, digits.length());
        }
        return out.toString();
    }

    private static void writeString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /**
     * Python's {@code sort_keys}: by Unicode code point. {@link String#compareTo} compares
     * UTF-16 units instead, which puts characters outside the BMP before U+E000..U+FFFF.
     */
    static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }
}
