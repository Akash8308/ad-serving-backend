package com.adserve.api;

import com.adserve.shared.AdFormat;
import com.adserve.shared.Money;
import com.adserve.shared.ValidationException;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Small helpers shared by the request mappers; every failure is a ValidationException (HTTP 400). */
public final class RequestValues {
    private RequestValues() { }

    public static <T> T required(T value, String field) {
        if (value == null) {
            throw new ValidationException(field + " is required");
        }
        return value;
    }

    public static Money inr(Long minor, String currency, String field) {
        required(minor, field);
        if (currency != null && !Money.INR.equalsIgnoreCase(currency)) {
            throw new ValidationException("only INR is supported");
        }
        return Money.inr(minor);
    }

    public static AdFormat adFormat(String text, String field) {
        required(text, field);
        try {
            return AdFormat.valueOf(text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ValidationException(field + " must be one of BANNER, INTERSTITIAL, NATIVE, VIDEO");
        }
    }

    public static Set<String> setOf(Collection<String> values) {
        return values == null ? Set.of() : new LinkedHashSet<>(values);
    }
}
