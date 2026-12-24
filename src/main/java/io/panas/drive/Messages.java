package io.panas.drive;

import java.text.MessageFormat;
import java.util.Locale;
import java.util.ResourceBundle;

final class Messages {
    private final Locale locale;
    private final ResourceBundle entries;

    Messages(String language) {
        locale = Locale.forLanguageTag(language);
        entries = ResourceBundle.getBundle("io.panas.drive.messages", locale,
                ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES));
    }

    Locale locale() {
        return locale;
    }

    String text(String key, Object... args) {
        String pattern = entries.getString(key);
        return args.length == 0 ? pattern : new MessageFormat(pattern, locale).format(args);
    }

    String status(String key) {
        return text(entries.containsKey("status." + key) ? "status." + key : "status.failed");
    }
}
