package com.walletcore.api.statement;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

public record StatementCursor(long beforeEntryId) {

    public StatementCursor {
        if (beforeEntryId < 0) {
            throw new InvalidCursorException();
        }
    }

    public static StatementCursor parse(String encoded) {
        try {
            byte[] decimalDigits = Base64.getUrlDecoder().decode(encoded);
            StatementCursor cursor = new StatementCursor(Long.parseLong(new String(decimalDigits, StandardCharsets.UTF_8)));
            if (!cursor.encoded().equals(encoded)) {
                throw new InvalidCursorException();
            }
            return cursor;
        } catch (IllegalArgumentException notBase64OrNotANumber) {
            throw new InvalidCursorException(notBase64OrNotANumber);
        }
    }

    public String encoded() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Long.toString(beforeEntryId).getBytes(StandardCharsets.UTF_8));
    }
}
