package com.personal.finance.service;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** How payee names are compared: banks spell the same payee in different ways, so only the first few words count. */
public final class Payees {

    private Payees() {
    }

    /** A stable key for a payee name; the same for SWIGGY, Swiggy and "swiggy order". */
    public static String key(String name) {
        if (name == null || name.isBlank()) {
            return "unknown";
        }
        List<String> words = Arrays.stream(name.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")).filter(w -> w.length() >= 3).limit(3).toList();
        return words.isEmpty() ? name.trim().toLowerCase(Locale.ROOT) : String.join(" ", words);
    }

    /** Whether a payee name contains the words in [needle], ignoring case and punctuation. */
    public static boolean contains(String name, String needle) {
        if (name == null || needle == null) {
            return false;
        }
        String a = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        String b = needle.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        return !b.isEmpty() && (" " + a + " ").contains(" " + b + " ");
    }
}
