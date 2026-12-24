package dev.difme.offermate.agent;

import java.util.ArrayList;
import java.util.List;

/** Comma-separated values as RFC 4180 has them: quoted fields may hold commas, line breaks and doubled quotes. */
final class Csv {
    private Csv() {}

    /** Every line that isn't empty. */
    static List<List<String>> rows(String text) {
        List<List<String>> out = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        int i = text.startsWith("\uFEFF") ? 1 : 0;
        for (; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c != '"') field.append(c);
                else if (i + 1 < text.length() && text.charAt(i + 1) == '"') field.append(text.charAt(++i));
                else quoted = false;
            } else if (c == '"' && field.isEmpty()) quoted = true;
            else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                row = end(out, row, field);
            } else field.append(c);
        }
        if (quoted) throw new Problem(422, "The statement ends inside a quoted value.");
        end(out, row, field);
        return out;
    }

    private static List<String> end(List<List<String>> out, List<String> row, StringBuilder field) {
        row.add(field.toString());
        field.setLength(0);
        if (row.size() > 1 || !row.get(0).isBlank()) out.add(row);
        return new ArrayList<>();
    }
}
