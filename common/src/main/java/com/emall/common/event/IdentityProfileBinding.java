package com.emall.common.event;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class IdentityProfileBinding {
    private static final Pattern MOBILE = Pattern.compile("1[3-9][0-9]{9}");

    private IdentityProfileBinding() {
    }

    public static boolean isCanonical(String mobile) {
        return mobile != null && MOBILE.matcher(mobile).matches();
    }

    public static String hash(String mobile) {
        if (!isCanonical(mobile)) {
            throw new IllegalArgumentException("a canonical customer mobile number is required");
        }
        try {
            byte[] bytes = ("identity-binding-v1:" + mobile).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest is unavailable", ex);
        }
    }

    public static boolean matches(String mobile, String bindingHash) {
        return isCanonical(mobile) && hash(mobile).equals(bindingHash);
    }
}
