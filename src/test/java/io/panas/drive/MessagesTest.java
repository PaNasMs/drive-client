package io.panas.drive;

import java.util.Locale;
import java.util.ResourceBundle;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MessagesTest {
    @Test
    void allSupportedLanguagesProvideTheSameKeys() {
        String base = "io.panas.drive.messages";
        ResourceBundle.Control exact = new ResourceBundle.Control() {
            @Override
            public java.util.List<Locale> getCandidateLocales(String name, Locale locale) {
                return java.util.List.of(locale);
            }

            @Override
            public Locale getFallbackLocale(String name, Locale locale) {
                return null;
            }
        };
        ResourceBundle english = ResourceBundle.getBundle(base, Locale.ROOT, exact);
        for (String language : java.util.List.of("ru", "uk")) {
            ResourceBundle translated = ResourceBundle.getBundle(base, Locale.forLanguageTag(language), exact);
            assertEquals(english.keySet(), translated.keySet(), language);
        }
    }

    @Test
    void unknownLanguageAndStatusFallBackToEnglish() {
        Messages messages = new Messages("fr");
        assertEquals(new Messages("en").status("failed"), messages.status("unknown"));
    }
}
