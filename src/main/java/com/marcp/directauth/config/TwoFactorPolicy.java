package com.marcp.directauth.config;

import java.util.Locale;

/** Quién tiene que tener la verificación en dos pasos (campo {@code twoFactor} de la config). */
public enum TwoFactorPolicy {
    /** Nadie puede activarla; las cuentas que ya la tienen la conservan y pueden quitarla. */
    DISABLED,
    /** Cada jugador decide. */
    OPTIONAL,
    /** Un op sin ella (también del Modo Online) no sale de la jaula hasta activarla. */
    OPS,
    /** Nadie sale de la jaula sin ella. */
    EVERYONE;

    public String configValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** @return null si el valor no es ninguno de los cuatro. */
    public static TwoFactorPolicy parse(String value) {
        if (value == null) return null;
        for (TwoFactorPolicy policy : values()) {
            if (policy.configValue().equals(value.trim().toLowerCase(Locale.ROOT))) return policy;
        }
        return null;
    }
}
