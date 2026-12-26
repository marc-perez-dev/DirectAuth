package com.marcp.directauth.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * Códigos de un solo uso basados en el tiempo (RFC 6238) con los parámetros que entienden todas
 * las apps de autenticación: HMAC-SHA1, 6 dígitos, pasos de 30 s. Barato (un HMAC por paso
 * comprobado), así que puede usarse en el hilo del servidor.
 */
public final class Totp {
    private Totp() {}

    private static final int SECRET_BYTES = 20; // 160 bits, lo que recomienda RFC 4226
    private static final long STEP_SECONDS = 30;
    private static final int DIGITS = 6;
    private static final int MODULUS = 1_000_000;
    // Pasos aceptados a cada lado del actual: cubre un reloj desajustado y el código que caduca
    // mientras se escribe
    private static final int WINDOW = 1;
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Secreto nuevo en Base32, como lo muestran y lo piden las apps. */
    public static String generateSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        RANDOM.nextBytes(bytes);
        return base32(bytes);
    }

    /**
     * Quita los espacios de lo que escribió el jugador ("123 456").
     * @return el código, o null si no son 6 dígitos.
     */
    public static String normalize(String input) {
        if (input == null) return null;
        String code = input.replace(" ", "");
        if (code.length() != DIGITS) return null;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        return code;
    }

    /**
     * @param code ya normalizado ({@link #normalize}).
     * @return el paso de tiempo al que corresponde el código (para no aceptarlo dos veces), o -1
     *         si no corresponde a ninguno de la ventana.
     */
    public static long matchingStep(String secret, String code, long nowMillis) {
        byte[] key = decodeBase32(secret);
        if (key == null || code == null) return -1;
        int expected = Integer.parseInt(code);
        long current = Math.floorDiv(nowMillis / 1000, STEP_SECONDS);
        long found = -1;
        // Se comprueban todos los pasos, sin salir antes, para no dar pistas por el tiempo
        for (long step = current - WINDOW; step <= current + WINDOW; step++) {
            if (codeAt(key, step) == expected && found < 0) found = step;
        }
        return found;
    }

    /** Paso de tiempo actual (para guardarlo como usado). */
    public static long currentStep(long nowMillis) {
        return Math.floorDiv(nowMillis / 1000, STEP_SECONDS);
    }

    /** Código para un paso concreto (lo usa {@link #matchingStep}; útil también en pruebas). */
    static int codeAt(byte[] key, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(longBytes(step));
            int offset = hash[hash.length - 1] & 0x0f;
            int binary = ((hash[offset] & 0x7f) << 24)
                | ((hash[offset + 1] & 0xff) << 16)
                | ((hash[offset + 2] & 0xff) << 8)
                | (hash[offset + 3] & 0xff);
            return binary % MODULUS;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA1 is not available", e);
        }
    }

    /**
     * URI que codifica el QR (formato de Google Authenticator, que entienden todas las apps).
     * @param issuer el servidor, para que el jugador distinga esta entrada de otras.
     */
    public static String otpauthUri(String issuer, String account, String secret) {
        // La cuenta lleva también el servidor: Duo Mobile ignora el emisor de las cuentas que no
        // tiene en su catálogo y solo enseña esta parte (las demás apps lo ven repetido)
        String label = encode(issuer) + ":" + encode(account + " @ " + issuer);
        // Sin algorithm/digits/period: SHA1, 6 y 30 son los valores por defecto del formato, y cada
        // byte de menos mantiene el QR en una versión con módulos más grandes en el mapa
        return "otpauth://totp/" + label + "?secret=" + secret + "&issuer=" + encode(issuer);
    }

    /** El secreto en grupos de 4 letras, más fácil de teclear a mano en la app. */
    public static String formatSecret(String secret) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < secret.length(); i += 4) {
            if (i > 0) out.append(' ');
            out.append(secret, i, Math.min(secret.length(), i + 4));
        }
        return out.toString();
    }

    private static String encode(String text) {
        // Las apps esperan %20, no '+'
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static byte[] longBytes(long value) {
        byte[] bytes = new byte[8];
        for (int i = 7; i >= 0; i--) {
            bytes[i] = (byte) (value & 0xff);
            value >>= 8;
        }
        return bytes;
    }

    static String base32(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte b : bytes) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32.charAt((buffer >> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) out.append(BASE32.charAt((buffer << (5 - bits)) & 31));
        return out.toString();
    }

    /** @return null si no es Base32 válido (p. ej. un valor corrupto en la base de datos). */
    static byte[] decodeBase32(String text) {
        if (text == null || text.isEmpty()) return null;
        String clean = text.replace(" ", "").replace("=", "").toUpperCase(Locale.ROOT);
        byte[] out = new byte[clean.length() * 5 / 8];
        int buffer = 0;
        int bits = 0;
        int index = 0;
        for (int i = 0; i < clean.length(); i++) {
            int value = BASE32.indexOf(clean.charAt(i));
            if (value < 0) return null;
            buffer = (buffer << 5) | value;
            bits += 5;
            if (bits >= 8) {
                out[index++] = (byte) (buffer >> (bits - 8));
                bits -= 8;
            }
        }
        return out;
    }
}
