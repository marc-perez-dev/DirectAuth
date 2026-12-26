package com.marcp.directauth.data;

import java.util.Locale;

public class UserData {
    private String username; // Nombre en minúsculas (clave)
    private String passwordHash; // Hash PBKDF2WithHmacSHA256 (ver LoginManager)
    private boolean isPremium; // Si es cuenta premium verificada
    private String onlineUUID; // UUID online si es premium (null si no)
    // UUID con la que juega la cuenta, sea cual sea su modo (ver MixinServerLoginPacketListenerImpl).
    // null = la que da el login: la offline de su nombre, o la de Mojang en las cuentas que
    // activaron el Modo Online antes de 1.3.1 (entonces sus datos se migraban a esa UUID).
    private String playerUUID;
    // UUID que eligió en /online (el jugador de su cuenta de Minecraft) y que solo pasa a ser
    // playerUUID cuando Mojang confirma al dueño al entrar. Hasta entonces, quien hizo /online sin
    // ser el dueño no consigue nada: si un admin le quita el Modo Online, se borra.
    private String pendingPlayerUUID;
    // Verificación en dos pasos (TOTP). null = desactivada. Base32, como lo enseñan las apps.
    private String totpSecret;
    // IP en la que no se pide el código hasta totpTrustedUntil (ms), si el admin lo permite
    // (twoFactorTrustIpDays). Las dos null si no hay ninguna.
    private String totpTrustedIp;
    private Long totpTrustedUntil;
    // Cuándo alguien escribió bien la contraseña pero no pasó el código (ms), para avisar al dueño
    private Long totpMissedAt;
    
    // Constructor para nuevos usuarios
    public UserData(String username, String passwordHash) {
        this.username = username.toLowerCase(Locale.ROOT);
        this.passwordHash = passwordHash;
        this.isPremium = false;
        this.onlineUUID = null;
    }
    
    // Getters y Setters
    public String getUsername() { return username; }
    public String getPasswordHash() { return passwordHash; }
    public boolean isPremium() { return isPremium; }
    public String getOnlineUUID() { return onlineUUID; }
    public String getPlayerUUID() { return playerUUID; }
    public String getPendingPlayerUUID() { return pendingPlayerUUID; }

    /** UUID con la que juega la cuenta, o null si es la que da el login offline de su nombre. */
    public String getAccountUUID() {
        if (playerUUID != null) return playerUUID;
        return isPremium ? onlineUUID : null; // Convertida antes de 1.3.1: sus datos están bajo la de Mojang
    }
    
    public void setPasswordHash(String hash) { this.passwordHash = hash; }
    public void setPremium(boolean premium) { this.isPremium = premium; }
    public void setOnlineUUID(String uuid) { this.onlineUUID = uuid; }
    public void setPlayerUUID(String uuid) { this.playerUUID = uuid; }
    public void setPendingPlayerUUID(String uuid) { this.pendingPlayerUUID = uuid; }

    public String getTotpSecret() { return totpSecret; }
    public boolean hasTwoFactor() { return totpSecret != null; }
    public Long getTotpMissedAt() { return totpMissedAt; }
    public void setTotpSecret(String secret) { this.totpSecret = secret; }
    public void setTotpTrustedIp(String ip) { this.totpTrustedIp = ip; }
    public void setTotpTrustedUntil(Long until) { this.totpTrustedUntil = until; }
    public void setTotpMissedAt(Long at) { this.totpMissedAt = at; }

    /** true si no hay que pedir el código a quien entra desde esta IP (ver twoFactorTrustIpDays). */
    public boolean isTrustedIp(String ip, long nowMillis) {
        return totpTrustedIp != null && totpTrustedUntil != null && totpTrustedIp.equals(ip) && nowMillis < totpTrustedUntil;
    }

    /**
     * UUID con la que entra la cuenta cuando Mojang ha confirmado a su dueño (o, si no es premium,
     * con su contraseña): la elegida en /online si aún está pendiente, si no {@link #getAccountUUID()}.
     */
    public String getJoinUUID() {
        if (isPremium && pendingPlayerUUID != null) return pendingPlayerUUID;
        return getAccountUUID();
    }
}
