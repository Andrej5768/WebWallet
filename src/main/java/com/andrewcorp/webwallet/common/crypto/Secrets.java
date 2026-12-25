package com.andrewcorp.webwallet.common.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Secrets that arrive from outside: tokens, codes, webhook secrets. */
public final class Secrets {

    private Secrets() {}

    /** Whether the two are the same, compared in a time that does not tell where they differ. */
    public static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
