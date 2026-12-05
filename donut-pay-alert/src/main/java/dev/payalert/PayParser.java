package dev.payalert;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PayParser {
    // The whole line must match, so someone typing "Bob paid you $1B" in chat is ignored.
    // A leading dot is a Bedrock player.
    private static final Pattern PAID = Pattern.compile(
            "^(\\.?[A-Za-z0-9_]{1,16}) paid you \\$\\s?([0-9][0-9,.]*[KMBT]?)\\.?$",
            Pattern.CASE_INSENSITIVE);

    public record Payment(String player, String amount) {}

    public static Payment parse(String message) {
        String clean = message.replaceAll("§.", "").trim();
        Matcher m = PAID.matcher(clean);
        if (!m.matches()) return null;
        String amount = m.group(2).replaceAll("[.,]$", "");
        return new Payment(m.group(1), amount);
    }
}
