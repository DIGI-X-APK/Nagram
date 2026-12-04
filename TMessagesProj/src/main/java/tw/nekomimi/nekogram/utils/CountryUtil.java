package tw.nekomimi.nekogram.utils;

import org.telegram.messenger.ApplicationLoader;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Country detection from a phone number, using assets/countries.txt (callingCode;ISO2;Name;pattern). */
public class CountryUtil {

    public static class Country {
        public final String callingCode;
        public final String iso;
        public final String name;

        Country(String callingCode, String iso, String name) {
            this.callingCode = callingCode;
            this.iso = iso;
            this.name = name;
        }

        public String flag() {
            return flagEmoji(iso);
        }
    }

    private static List<Country> countries;

    private static synchronized List<Country> load() {
        if (countries != null) {
            return countries;
        }
        countries = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                ApplicationLoader.applicationContext.getAssets().open("countries.txt"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(";");
                if (parts.length >= 3) {
                    countries.add(new Country(parts[0].trim(), parts[1].trim(), parts[2].trim()));
                }
            }
        } catch (Exception ignored) {
        }
        return countries;
    }

    /** Longest calling-code prefix match. Shared codes prefer the common country (+1 = USA, +7 = Russia, +44 = UK). */
    public static Country byPhone(String phone) {
        if (phone == null) {
            return null;
        }
        String digits = phone.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return null;
        }
        Country best = null;
        for (Country c : load()) {
            if (digits.startsWith(c.callingCode)) {
                if (best == null || c.callingCode.length() > best.callingCode.length()
                        || (c.callingCode.length() == best.callingCode.length() && isPreferred(c.iso))) {
                    best = c;
                }
            }
        }
        return best;
    }

    private static boolean isPreferred(String iso) {
        return "US".equals(iso) || "RU".equals(iso) || "GB".equals(iso);
    }

    public static String flagEmoji(String iso) {
        if (iso == null || iso.length() != 2) {
            return "";
        }
        String up = iso.toUpperCase();
        return new String(Character.toChars(0x1F1E6 + up.charAt(0) - 'A'))
                + new String(Character.toChars(0x1F1E6 + up.charAt(1) - 'A'));
    }

    public static String flagForPhone(String phone) {
        Country c = byPhone(phone);
        return c == null ? "" : c.flag();
    }
}
