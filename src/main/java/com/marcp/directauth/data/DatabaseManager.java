package com.marcp.directauth.data;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.sql.*;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import java.util.Locale;
import java.util.Map;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Acceso a SQLite. TODAS las operaciones públicas son asíncronas y se ejecutan en un único
 * hilo (dbExecutor), de modo que quedan serializadas: una comprobación seguida de una escritura
 * dentro de la misma tarea es atómica respecto al resto de operaciones.
 */
public class DatabaseManager {
    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Versión del esquema, guardada en PRAGMA user_version (0 = DirectAuth 1.2.0 o anterior).
     * Súbela con cada cambio de esquema: al arrancar con una base de datos de una versión
     * anterior se guarda antes una copia automática (ver {@link #backupBeforeUpgrade}).
     */
    private static final int SCHEMA_VERSION = 4;
    private static final DateTimeFormatter BACKUP_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private final Path dbPath;
    private final String connectionString;
    private Connection connection;
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "DirectAuth-Database");
        thread.setDaemon(true);
        return thread;
    });

    /** Resultado de un intento de registro. */
    public enum RegistrationResult { OK, ALREADY_REGISTERED, IP_LIMIT_REACHED, CHARACTER_TAKEN }

    /**
     * Lo que hace falta para dejar pasar un login.
     * @param user la cuenta, o null si no está registrada.
     * @param playedBy la OTRA cuenta a la que pertenece el jugador que se cargaría, o null.
     */
    public record LoginData(UserData user, String playedBy) {}

    /** Resultado de cambiar la UUID con la que juega una cuenta. */
    public enum UuidChange { UPDATED, NOT_FOUND, ALREADY_PREMIUM, IN_USE }

    /** @param usedBy con {@link UuidChange#IN_USE}, la cuenta que ya juega con esa UUID. */
    public record UuidChangeResult(UuidChange status, String usedBy) {}

    @FunctionalInterface
    private interface SqlTask<T> {
        T run() throws SQLException;
    }

    public DatabaseManager(Path worldPath) {
        // Guardamos en world/serverconfig/directauth.db
        this.dbPath = worldPath.resolve("serverconfig").resolve("directauth.db");
        this.connectionString = "jdbc:sqlite:" + dbPath.toString();

        // NeoForge crea world/serverconfig para sus propias configs; Fabric no
        try {
            Files.createDirectories(dbPath.getParent());
        } catch (IOException e) {
            throw new RuntimeException("CRITICAL: Could not create " + dbPath.getParent(), e);
        }

        initDatabase();

        // MIGRACIÓN AUTOMÁTICA: Si existe el JSON viejo, lo importamos
        Path oldJsonPath = worldPath.resolve("serverconfig").resolve("DirectAuth_users.json");
        if (Files.exists(oldJsonPath)) {
            migrateFromJson(oldJsonPath);
        }
    }

    private void initDatabase() {
        try {
            // 1. Forzamos la carga del driver (Crucial en entornos moddeados)
            Class.forName("org.sqlite.JDBC");

            // 2. Establecemos conexión
            connection = DriverManager.getConnection(connectionString);

            // 3. Copia de seguridad si la base de datos es de una versión anterior del mod
            int storedVersion = readSchemaVersion();
            if (storedVersion < SCHEMA_VERSION && usersTableExists()) {
                backupBeforeUpgrade(storedVersion);
            } else if (storedVersion > SCHEMA_VERSION) {
                LOGGER.warn("DirectAuth: directauth.db was last used by a newer version of DirectAuth (schema {}, this version understands {}). If something does not work, restore the backup that version made before upgrading.",
                        storedVersion, SCHEMA_VERSION);
            }

            try (Statement stmt = connection.createStatement()) {
                // Creamos la tabla si no existe
                stmt.execute("CREATE TABLE IF NOT EXISTS users (" +
                        "username TEXT PRIMARY KEY, " +
                        "passwordHash TEXT NOT NULL, " +
                        "isPremium INTEGER DEFAULT 0, " +
                        "onlineUUID TEXT, " +
                        "registrationIp TEXT, " + // Nueva columna
                        "offlineUUID TEXT, " +
                        "playerUUID TEXT, " +
                        "pendingPlayerUUID TEXT, " +
                        "totpSecret TEXT, " +
                        "totpLastStep INTEGER, " +
                        "totpTrustedIp TEXT, " +
                        "totpTrustedUntil INTEGER, " +
                        "totpMissedAt INTEGER" +
                        ");");

                // MIGRACIÓN PARA SERVIDORES ANTIGUOS
                // Intentamos añadir la columna 'registrationIp' a la tabla existente.
                // Si la columna ya existe, SQLite lanzará un error que ignoraremos de forma segura.
                try {
                    stmt.execute("ALTER TABLE users ADD COLUMN registrationIp TEXT;");
                    LOGGER.info("DirectAuth: Database updated (IP column added).");
                } catch (SQLException ignored) {
                    // La columna ya existe, no hacemos nada.
                }
                // UUID offline exacta de las cuentas premium. La usaban 1.2.x-1.3.0 para migrar
                // los datos de vuelta; ya no se lee, pero esas versiones la esperan.
                try {
                    stmt.execute("ALTER TABLE users ADD COLUMN offlineUUID TEXT;");
                    LOGGER.info("DirectAuth: Database updated (offlineUUID column added).");
                } catch (SQLException ignored) {
                    // La columna ya existe, no hacemos nada.
                }
                // UUID con la que juega la cuenta (ver UserData)
                try {
                    stmt.execute("ALTER TABLE users ADD COLUMN playerUUID TEXT;");
                    LOGGER.info("DirectAuth: Database updated (playerUUID column added).");
                } catch (SQLException ignored) {
                    // La columna ya existe, no hacemos nada.
                }

                // UUID elegida en /online pendiente de que Mojang confirme al dueño (ver UserData)
                try {
                    stmt.execute("ALTER TABLE users ADD COLUMN pendingPlayerUUID TEXT;");
                    LOGGER.info("DirectAuth: Database updated (pendingPlayerUUID column added).");
                } catch (SQLException ignored) {
                    // La columna ya existe, no hacemos nada.
                }

                // Verificación en dos pasos (ver UserData). Las versiones anteriores ignoran estas
                // columnas: con ellas, las cuentas entran solo con la contraseña.
                for (String column : new String[] {"totpSecret TEXT", "totpLastStep INTEGER", "totpTrustedIp TEXT",
                        "totpTrustedUntil INTEGER", "totpMissedAt INTEGER"}) {
                    try {
                        stmt.execute("ALTER TABLE users ADD COLUMN " + column + ";");
                        LOGGER.info("DirectAuth: Database updated ({} column added).", column.substring(0, column.indexOf(' ')));
                    } catch (SQLException ignored) {
                        // La columna ya existe, no hacemos nada.
                    }
                }

                if (storedVersion < SCHEMA_VERSION) {
                    stmt.execute("PRAGMA user_version = " + SCHEMA_VERSION);
                }
            }
        } catch (ClassNotFoundException e) {
            throw new RuntimeException("CRITICAL: SQLite driver not found. Make sure the library is bundled with the mod.", e);
        } catch (SQLException e) {
            throw new RuntimeException("CRITICAL: Failed to connect to the SQLite database.", e);
        }
    }

    private int readSchemaVersion() throws SQLException {
        try (Statement stmt = connection.createStatement(); ResultSet rs = stmt.executeQuery("PRAGMA user_version")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private boolean usersTableExists() throws SQLException {
        try (PreparedStatement pstmt = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'users'");
             ResultSet rs = pstmt.executeQuery()) {
            return rs.next();
        }
    }

    /**
     * Guarda una copia de la base de datos tal como estaba antes de actualizar el esquema, para
     * poder volver a la versión anterior del mod sin depender de que el admin hiciera una copia.
     * Si falla, se registra y se sigue: la actualización no impide usar versiones anteriores.
     */
    private void backupBeforeUpgrade(int storedVersion) {
        Path backup = dbPath.resolveSibling("directauth-backup-" + LocalDateTime.now().format(BACKUP_TIMESTAMP) + ".db");
        // VACUUM INTO hace una copia consistente a través de SQLite (no copia el fichero a medias)
        try (PreparedStatement pstmt = connection.prepareStatement("VACUUM INTO ?")) {
            pstmt.setString(1, backup.toString());
            pstmt.execute();
            LOGGER.info("DirectAuth: Upgrading directauth.db from schema {} to {}. A copy of the previous database was saved as {}",
                    storedVersion, SCHEMA_VERSION, backup.getFileName());
        } catch (SQLException e) {
            LOGGER.error("DirectAuth: Could not back up directauth.db before upgrading it from schema {} to {}: {}",
                    storedVersion, SCHEMA_VERSION, e.getMessage());
        }
    }

    /** Espera a que terminen las escrituras encoladas antes de cerrar la conexión. */
    public void close() {
        dbExecutor.shutdown();
        try {
            if (!dbExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                LOGGER.warn("DirectAuth: Pending database operations did not finish in time.");
                dbExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            dbExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        try {
            if (connection != null && !connection.isClosed()) {
                connection.close();
            }
        } catch (SQLException e) {
            LOGGER.error("DirectAuth: Error closing the database", e);
        }
    }

    /** Clave de la cuenta: nombre en minúsculas independiente del locale del sistema. */
    private static String key(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    /**
     * Versiones antiguas guardaban el nombre con toLowerCase() del locale del sistema (en un
     * servidor turco 'I' pasa a 'ı'). Las consultas buscan ambas variantes con
     * "username IN (?, ?)" para seguir encontrando esas filas.
     */
    private static final String KEY_MATCH = "username IN (?, ?)";

    private static int bindKey(PreparedStatement pstmt, int index, String username) throws SQLException {
        pstmt.setString(index, key(username));
        pstmt.setString(index + 1, username.toLowerCase());
        return index + 2;
    }

    private <T> CompletableFuture<T> submit(SqlTask<T> task) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return task.run();
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            }, dbExecutor);
        } catch (RejectedExecutionException e) {
            // La base de datos ya se cerró (servidor apagándose)
            return CompletableFuture.failedFuture(e);
        }
    }

    // --- MÉTODOS CRUD (asíncronos) ---

    public CompletableFuture<UserData> getUserAsync(String username) {
        return submit(() -> getUser(username));
    }

    /**
     * La cuenta y, si el login le daría la UUID offline de su nombre (no hay cuenta, o no tiene
     * otra guardada), si ese jugador es de otra cuenta: un admin se lo dio con /directauth uuid.
     * Tener cuenta no basta para abrirlo, porque la UUID offline depende de las mayúsculas y la
     * cuenta no: quien registra "foo" podría entrar después como "Foo". Una UUID guardada en la
     * propia cuenta es suya (nadie guarda la de otra: ver setPlayerUUIDAsync).
     */
    public CompletableFuture<LoginData> getLoginAsync(String username, String offlineUUID) {
        return submit(() -> {
            UserData user = getUser(username);
            boolean ownUUID = user != null && user.getJoinUUID() != null;
            return new LoginData(user, ownUUID ? null : accountPlayingWith(offlineUUID, username));
        });
    }

    /**
     * Cambia solo el Modo Online (sin tocar la contraseña, para no pisar un cambio concurrente).
     * @param playerUUID UUID con la que seguirá jugando la cuenta (ver UserData).
     * @return true si la cuenta existía y se actualizó.
     */
    public CompletableFuture<Boolean> setOnlineModeAsync(String username, boolean premium, String onlineUUID, String playerUUID) {
        return submit(() -> {
            String sql = "UPDATE users SET isPremium = ?, onlineUUID = ?, offlineUUID = NULL, playerUUID = ?, pendingPlayerUUID = NULL WHERE " + KEY_MATCH;
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setInt(1, premium ? 1 : 0);
                pstmt.setString(2, onlineUUID);
                pstmt.setString(3, playerUUID);
                bindKey(pstmt, 4, username);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /**
     * Cambia solo la contraseña (y olvida el aviso de que la anterior se usó sin pasar la
     * verificación en dos pasos: ya no sirve). @return true si la cuenta existía.
     */
    public CompletableFuture<Boolean> updatePasswordAsync(String username, String passwordHash) {
        return submit(() -> {
            String sql = "UPDATE users SET passwordHash = ?, totpMissedAt = NULL WHERE " + KEY_MATCH;
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, passwordHash);
                bindKey(pstmt, 2, username);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /**
     * Sustituye el hash solo si no ha cambiado mientras tanto (p. ej. al regenerar un hash
     * antiguo tras un login, sin pisar un /directauth resetpass concurrente).
     */
    public CompletableFuture<Boolean> replacePasswordHashAsync(String username, String expectedHash, String newHash) {
        return submit(() -> {
            String sql = "UPDATE users SET passwordHash = ? WHERE " + KEY_MATCH + " AND passwordHash = ?";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, newHash);
                bindKey(pstmt, 2, username);
                pstmt.setString(4, expectedHash);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /** @return true si la cuenta existía y se borró. */
    public CompletableFuture<Boolean> deleteUserAsync(String username) {
        return submit(() -> {
            String sql = "DELETE FROM users WHERE " + KEY_MATCH;
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                bindKey(pstmt, 1, username);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /**
     * Cambia la UUID con la que juega la cuenta, sin tocar su modo ni su contraseña, y sin mover
     * ningún fichero: su próxima entrada carga el jugador guardado bajo esa UUID. Se niega si otra
     * cuenta ya juega con ella (dos cuentas compartirían jugador y se echarían al entrar); la
     * comprobación y el UPDATE van en la misma tarea.
     */
    public CompletableFuture<UuidChangeResult> setPlayerUUIDAsync(String username, String playerUUID) {
        return submit(() -> {
            String usedBy = accountPlayingWith(playerUUID, username);
            if (usedBy != null) return new UuidChangeResult(UuidChange.IN_USE, usedBy);
            String sql = "UPDATE users SET playerUUID = ?, offlineUUID = NULL, pendingPlayerUUID = NULL WHERE " + KEY_MATCH;
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, playerUUID);
                bindKey(pstmt, 2, username);
                return new UuidChangeResult(pstmt.executeUpdate() > 0 ? UuidChange.UPDATED : UuidChange.NOT_FOUND, null);
            }
        });
    }

    /**
     * Activa el Modo Online desde /online, solo si la cuenta sigue sin él y ninguna otra cuenta
     * juega con la UUID con la que se queda.
     * @param pendingPlayerUUID la UUID elegida si cambia (se aplica al entrar con Mojang), o null.
     */
    public CompletableFuture<UuidChangeResult> enableOnlineModeAsync(String username, String onlineUUID, String playerUUID, String pendingPlayerUUID) {
        return submit(() -> {
            String usedBy = accountPlayingWith(pendingPlayerUUID != null ? pendingPlayerUUID : playerUUID, username);
            if (usedBy != null) return new UuidChangeResult(UuidChange.IN_USE, usedBy);
            String sql = "UPDATE users SET isPremium = 1, onlineUUID = ?, offlineUUID = NULL, playerUUID = ?, pendingPlayerUUID = ? WHERE " + KEY_MATCH + " AND isPremium = 0";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, onlineUUID);
                pstmt.setString(2, playerUUID);
                pstmt.setString(3, pendingPlayerUUID);
                bindKey(pstmt, 4, username);
                if (pstmt.executeUpdate() > 0) return new UuidChangeResult(UuidChange.UPDATED, null);
            }
            return new UuidChangeResult(userExists(username) ? UuidChange.ALREADY_PREMIUM : UuidChange.NOT_FOUND, null);
        });
    }

    /**
     * Mojang confirmó al dueño de la cuenta y entró con la UUID pendiente: pasa a ser la suya.
     * @return true si seguía pendiente (y la cuenta en Modo Online).
     */
    public CompletableFuture<Boolean> applyPendingPlayerUUIDAsync(String username, String pendingPlayerUUID) {
        return submit(() -> {
            String sql = "UPDATE users SET playerUUID = pendingPlayerUUID, pendingPlayerUUID = NULL WHERE " + KEY_MATCH
                    + " AND isPremium = 1 AND pendingPlayerUUID = ?";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                int i = bindKey(pstmt, 1, username);
                pstmt.setString(i, pendingPlayerUUID);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    // --- Verificación en dos pasos ---

    /**
     * Activa la verificación en dos pasos con un secreto que el jugador acaba de confirmar con el
     * código del paso {@code usedStep}. @return false si la cuenta ya no existe o ya la tenía.
     */
    public CompletableFuture<Boolean> enableTwoFactorAsync(String username, String secret, long usedStep, String trustedIp, Long trustedUntil) {
        return submit(() -> {
            String sql = "UPDATE users SET totpSecret = ?, totpLastStep = ?, totpTrustedIp = ?, totpTrustedUntil = ?, totpMissedAt = NULL WHERE "
                    + KEY_MATCH + " AND totpSecret IS NULL";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, secret);
                pstmt.setLong(2, usedStep);
                pstmt.setString(3, trustedIp);
                setNullableLong(pstmt, 4, trustedUntil);
                bindKey(pstmt, 5, username);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /**
     * Gasta un código: solo si el secreto sigue siendo el mismo y ese paso de tiempo (o uno
     * posterior) no se usó ya, así que un código visto por otro no vale dos veces. Comprobación y
     * escritura en la misma sentencia.
     * @param trustedIp si no es null, IP en la que no se volverá a pedir el código hasta {@code trustedUntil}.
     * @return false si el código ya se usó o el secreto cambió.
     */
    public CompletableFuture<Boolean> useTwoFactorCodeAsync(String username, String secret, long step, String trustedIp, Long trustedUntil) {
        return submit(() -> {
            String sql = "UPDATE users SET totpLastStep = ?, totpTrustedIp = COALESCE(?, totpTrustedIp), "
                    + "totpTrustedUntil = CASE WHEN ? IS NULL THEN totpTrustedUntil ELSE ? END WHERE " + KEY_MATCH
                    + " AND totpSecret = ? AND (totpLastStep IS NULL OR totpLastStep < ?)";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setLong(1, step);
                pstmt.setString(2, trustedIp);
                pstmt.setString(3, trustedIp);
                setNullableLong(pstmt, 4, trustedUntil);
                int i = bindKey(pstmt, 5, username);
                pstmt.setString(i, secret);
                pstmt.setLong(i + 1, step);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /**
     * Desactiva la verificación en dos pasos.
     * @param secret si no es null, solo si sigue siendo ese secreto y el código del paso
     *               {@code step} no se usó ya (lo pide el propio jugador); null = admin, sin condiciones.
     * @return false si no la tenía (o el código ya se usó).
     */
    public CompletableFuture<Boolean> disableTwoFactorAsync(String username, String secret, long step) {
        return submit(() -> {
            String sql = "UPDATE users SET totpSecret = NULL, totpLastStep = NULL, totpTrustedIp = NULL, totpTrustedUntil = NULL, totpMissedAt = NULL WHERE "
                    + KEY_MATCH + (secret != null ? " AND totpSecret = ? AND (totpLastStep IS NULL OR totpLastStep < ?)" : " AND totpSecret IS NOT NULL");
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                int i = bindKey(pstmt, 1, username);
                if (secret != null) {
                    pstmt.setString(i, secret);
                    pstmt.setLong(i + 1, step);
                }
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    /**
     * Anota que alguien escribió bien la contraseña pero no pasó la verificación en dos pasos
     * (se avisa al dueño en su próximo login), o lo olvida con {@code at} null tras avisarle.
     */
    public CompletableFuture<Boolean> setTwoFactorMissedAsync(String username, Long at) {
        return submit(() -> {
            String sql = "UPDATE users SET totpMissedAt = ? WHERE " + KEY_MATCH + " AND totpSecret IS NOT NULL";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                setNullableLong(pstmt, 1, at);
                bindKey(pstmt, 2, username);
                return pstmt.executeUpdate() > 0;
            }
        });
    }

    private static void setNullableLong(PreparedStatement pstmt, int index, Long value) throws SQLException {
        if (value == null) {
            pstmt.setNull(index, Types.INTEGER);
        } else {
            pstmt.setLong(index, value);
        }
    }

    /**
     * Comprobación previa (sin escribir) para no gastar un hash en registros que se van a rechazar.
     * @param playerUUID ver {@link #registerUserAsync}.
     */
    public CompletableFuture<RegistrationResult> checkRegistrationAsync(String username, String playerUUID, String ip, int maxAccountsPerIP) {
        return submit(() -> checkRegistration(username, playerUUID, ip, maxAccountsPerIP));
    }

    /**
     * Registra la cuenta si sigue cumpliendo las condiciones. La comprobación y el INSERT se
     * ejecutan en la misma tarea del hilo de la DB, así que no hay carrera entre registros, ni con
     * un admin que le dé a otra cuenta el jugador de quien se está registrando.
     * @param playerUUID la UUID offline con la que está conectado, que no puede ser de otra cuenta;
     *                   null = no se comprueba (no se la dio DirectAuth: servidor en online-mode).
     */
    public CompletableFuture<RegistrationResult> registerUserAsync(String username, String playerUUID, String passwordHash, String ip, int maxAccountsPerIP) {
        return submit(() -> {
            RegistrationResult check = checkRegistration(username, playerUUID, ip, maxAccountsPerIP);
            if (check != RegistrationResult.OK) return check;

            String sql = "INSERT INTO users(username, passwordHash, isPremium, onlineUUID, registrationIp) VALUES(?,?,0,NULL,?)";
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, key(username));
                pstmt.setString(2, passwordHash);
                pstmt.setString(3, ip);
                pstmt.executeUpdate();
            }
            return RegistrationResult.OK;
        });
    }

    // --- Implementación síncrona (solo desde dbExecutor) ---

    private RegistrationResult checkRegistration(String username, String playerUUID, String ip, int maxAccountsPerIP) throws SQLException {
        if (userExists(username)) return RegistrationResult.ALREADY_REGISTERED;
        if (playerUUID != null && accountPlayingWith(playerUUID, username) != null) return RegistrationResult.CHARACTER_TAKEN;
        if (countAccountsByIP(ip) >= maxAccountsPerIP) return RegistrationResult.IP_LIMIT_REACHED;
        return RegistrationResult.OK;
    }

    private int countAccountsByIP(String ip) throws SQLException {
        if (ip == null) return 0;
        String sql = "SELECT COUNT(*) FROM users WHERE registrationIp = ?";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            pstmt.setString(1, ip);
            try (ResultSet rs = pstmt.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /**
     * Otra cuenta que juega con esa UUID (ver {@link UserData#getAccountUUID()}), o null. Las
     * cuentas offline sin UUID guardada juegan con la offline de su nombre, que depende de las
     * mayúsculas con las que entren: esas no se pueden comprobar aquí.
     */
    private String accountPlayingWith(String uuid, String exceptUsername) throws SQLException {
        String sql = "SELECT username FROM users WHERE username NOT IN (?, ?) AND (lower(playerUUID) = lower(?)"
                + " OR lower(pendingPlayerUUID) = lower(?)"
                + " OR (playerUUID IS NULL AND isPremium = 1 AND lower(onlineUUID) = lower(?))) LIMIT 1";
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            int i = bindKey(pstmt, 1, exceptUsername);
            pstmt.setString(i, uuid);
            pstmt.setString(i + 1, uuid);
            pstmt.setString(i + 2, uuid);
            try (ResultSet rs = pstmt.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private UserData getUser(String username) throws SQLException {
        String sql = "SELECT * FROM users WHERE " + KEY_MATCH;
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            bindKey(pstmt, 1, username);
            try (ResultSet rs = pstmt.executeQuery()) {
                if (rs.next()) {
                    UserData data = new UserData(rs.getString("username"), rs.getString("passwordHash"));
                    data.setPremium(rs.getInt("isPremium") == 1);
                    data.setOnlineUUID(rs.getString("onlineUUID"));
                    data.setPlayerUUID(rs.getString("playerUUID"));
                    data.setPendingPlayerUUID(rs.getString("pendingPlayerUUID"));
                    data.setTotpSecret(rs.getString("totpSecret"));
                    data.setTotpTrustedIp(rs.getString("totpTrustedIp"));
                    data.setTotpTrustedUntil(nullableLong(rs, "totpTrustedUntil"));
                    data.setTotpMissedAt(nullableLong(rs, "totpMissedAt"));
                    return data;
                }
            }
        }
        return null;
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private boolean userExists(String username) throws SQLException {
        String sql = "SELECT 1 FROM users WHERE " + KEY_MATCH;
        try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
            bindKey(pstmt, 1, username);
            try (ResultSet rs = pstmt.executeQuery()) {
                return rs.next();
            }
        }
    }

    // --- MIGRACIÓN (Solo se ejecuta una vez) ---
    private void migrateFromJson(Path jsonPath) {
        LOGGER.info("DirectAuth: Migrating JSON database to SQLite...");
        Map<String, UserData> legacyUsers;
        try {
            String jsonContent = Files.readString(jsonPath);
            legacyUsers = new Gson().fromJson(jsonContent, new TypeToken<Map<String, UserData>>(){}.getType());
        } catch (IOException | JsonParseException e) {
            LOGGER.error("DirectAuth: Could not read {} ({}). The file was left in place; fix it and restart to retry the import.", jsonPath, e.getMessage());
            return;
        }

        if (legacyUsers != null) {
            String sql = "INSERT OR IGNORE INTO users(username, passwordHash, isPremium, onlineUUID) VALUES(?,?,?,?)";
            try {
                // Usamos una transacción para que sea rápido (y todo-o-nada)
                connection.setAutoCommit(false);
                try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                    for (Map.Entry<String, UserData> entry : legacyUsers.entrySet()) {
                        UserData user = entry.getValue();
                        // La clave del mapa era el nombre en minúsculas; la usamos si falta el campo
                        String username = user != null && user.getUsername() != null ? user.getUsername() : entry.getKey();
                        if (user == null || username == null || user.getPasswordHash() == null) {
                            LOGGER.warn("DirectAuth: Skipping malformed legacy user entry '{}'", entry.getKey());
                            continue;
                        }
                        pstmt.setString(1, key(username));
                        pstmt.setString(2, user.getPasswordHash());
                        pstmt.setInt(3, user.isPremium() ? 1 : 0);
                        pstmt.setString(4, user.getOnlineUUID());
                        pstmt.addBatch();
                    }
                    pstmt.executeBatch();
                    connection.commit();
                } catch (SQLException e) {
                    connection.rollback();
                    LOGGER.error("DirectAuth: JSON import failed and was rolled back. {} was left in place; restart to retry.", jsonPath, e);
                    return; // No renombramos: la importación se reintentará en el siguiente arranque
                } finally {
                    connection.setAutoCommit(true);
                }
            } catch (SQLException e) {
                LOGGER.error("DirectAuth: JSON import failed. {} was left in place; restart to retry.", jsonPath, e);
                return;
            }
        }

        try {
            // Renombrar el JSON para no volver a importarlo (solo tras un commit correcto)
            Files.move(jsonPath, jsonPath.resolveSibling("DirectAuth_users.json.MIGRATED"));
            LOGGER.info("DirectAuth: Migration completed.");
        } catch (IOException e) {
            LOGGER.error("DirectAuth: Imported users, but could not rename {}: {}", jsonPath, e.getMessage());
        }
    }
}
