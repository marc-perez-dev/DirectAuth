package com.marcp.directauth.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.file.*;
import java.util.Map;

public class LangConfig {
    // --- General Messages ---
    public String msgWelcome = "§eWelcome! Use §a/register <password>§e to create your account.";
    public String msgLoginRequest = "§eUse §a/login <password>§e to authenticate.";
    public String msgAuthReminder = "§cYou must authenticate: /register <password> or /login <password>";
    public String errNotPlayer = "Only players can use this command.";
    public String errInternal = "§cAn internal error occurred. Please try again later.";
    public String errOperationPending = "§cPlease wait, your previous request is still being processed.";
    
    // --- Registration Messages ---
    public String errAlreadyRegistered = "§cYou already have an account. Use §e/login <password>";
    public String errPasswordTooShort = "§cPassword must be at least %d characters long.";
    public String errPasswordTooLong = "§cPassword cannot be longer than %d characters.";
    public String msgRegistered = "§a✓ Account registered successfully.";
    public String msgPremiumEnableHint = "§7Do you have a paid Minecraft account? Use §b/online§7 to enable auto-login.";
    public String errRegistrationCooldown = "§cPlease wait a moment before registering.";
    public String errIpLimitReached = "§cRegistration limit reached for this IP address.";
    public String errCharacterTaken = "§cThis character now belongs to another account.\n§eIf it is yours, ask an administrator.";
    
    // --- Login Messages ---
    public String errNotRegistered = "§cYou do not have an account. Use §e/register <password>";
    public String errAlreadyAuthenticated = "§eYou are already authenticated.";
    public String errCooldown = "§cPlease wait a few seconds before trying again.";
    public String errMaxAttempts = "§cToo many failed attempts. Please try again later.";
    public String msgAuthenticated = "§a✓ Authenticated successfully.";
    public String errWrongPassword = "§cIncorrect password (%d/%d attempts).";
    // Used where there is no attempt tracking (e.g. /unregister, /online), so it omits the counter.
    public String errWrongPasswordSimple = "§cIncorrect password.";
    public String msgTimeout = "§cLogin timed out.\n§7Please authenticate faster next time.";
    
    // --- Online Mode (formerly Premium) Messages ---
    public String msgPremiumHint = "§7Own a legitimate account? Use §b/online§7 after logging in.";
    public String msgAutoLogin = "§a✓ Automatically authenticated (Online Mode).";
    public String msgPremiumError = "§cAuthentication Error\n§7This account is registered in Online Mode,\n§7but your UUID does not match.\n§7If you own this account, contact an administrator.";
    public String errNotAuthenticated = "§cYou must authenticate first.";
    public String errUserNotFound = "§cError: Account not found.";
    public String msgAlreadyPremium = "§eYour account is already set to Online Mode.";
    public String msgVerifying = "§eVerifying account with Mojang...";
    public String errMojangNotFound = "§cNo paid Minecraft account found with this username.";
    public String errMojangUnavailable = "§cCould not reach Mojang's servers. Please try again later.";
    public String msgMojangHint = "§7Ensure you are using a legitimate Minecraft account.";
    public String errUUIDMismatch = "§cYour UUID does not match the Mojang account.";
    public String msgSessionHint = "§7You are using an offline session.";
    public String msgPremiumEnabled = "§a✓ Online Mode enabled. From your next join you will be logged in automatically with your Minecraft account.";
    public String msgAutoLoginHint = "§7Auto-login is now enabled for this account.";
    public String msgOnlineModeKeepsData = "§eYour inventory, progress and mod data stay as they are: Online Mode only changes how you log in (automatically, with your Minecraft account, instead of with a password).";

    // --- Admin Messages ---
    public String msgPremiumWarning = "§cWARNING! §7You are about to enable Online Mode.\n§7If you do not own this account, §cyou will lose access.\n§7Type §b/online <your_password> §7to confirm.";
    public String msgAdminPremiumUpdated = "§aOnline Mode status updated for %s: %s";
    public String errAdminUserNotFound = "§cUser %s does not exist in the database.";
    public String errAdminUsage = "§cUsage: /directauth online <user> <true|false>";
    public String errAdminUsageReset = "§cUsage: /directauth resetpass <user> <newPassword>";
    public String errAdminUsageUnregister = "§cUsage: /directauth unregister <user>";
    public String msgConfigReloaded = "§a✓ DirectAuth configuration reloaded.";
    public String errConfigReloadFailed = "§cDirectAuth-config.json could not be read (see the server log). The previous settings are still active.";
    public String errAdminEnableNeedsPlayer = "§c%s must be online and logged in to enable their Online Mode: their account keeps the UUID they play with, and it depends on the exact case of their name.";
    public String msgAdminPasswordResetKick = "§eAn administrator reset your password.\n§ePlease rejoin and log in with the new one.";
    public String msgLangReset = "§a✓ DirectAuth built-in (English/Spanish) language files reset to defaults.";

    // --- Restriction Messages ---
    public String msgNoDrop = "§cYou cannot drop items before authenticating.";
    public String msgUseCommands = "§cPlease use commands to authenticate first.";
    
    // --- Account Management & Confirmation ---
    public String msgConfirmRequest = "§e⚠️ Confirmation Required!\n§7You are about to perform a sensitive action.\n§7Type §6/directauth confirm§7 to proceed.";
    public String msgPasswordChanged = "§a✓ Password updated successfully.";
    public String msgPasswordChangedElsewhere = "§eThe password of this account was changed.\n§ePlease rejoin and log in again.";
    public String msgAccountDeleted = "§cYour account has been deleted.";
    public String errOldPasswordWrong = "§cThe old password is incorrect.";
    public String errNoPendingAction = "§cYou have no pending action to confirm.";
    public String msgActionExpired = "§cThe confirmation request has expired.";
    
    // --- Session Messages ---
    public String msgSessionRestored = "§aWelcome back. Session restored automatically.";
    public String msgLogoutSuccess = "§cLogged out successfully.";

    // --- Admin Management ---
    public String msgAdminResetSuccess = "§aPassword reset for user %s.";
    public String msgAdminUnregisterSuccess = "§aUser %s has been removed from the database.";

    // --- Account UUID (/directauth uuid, choice in /online) ---
    public String errAdminUsageUuid = "§cUsage: /directauth uuid <user> [offline|mojang|<uuid>]";
    public String msgUuidHeader = "§eUUIDs of %s:";
    public String msgUuidNotRegistered = "§7%s has no account yet.";
    public String msgUuidPlaysWith = "§7Plays with: §f%s";
    public String msgUuidPlaysWithLogin = "§7Plays with: §fthe offline UUID of the name they join with";
    public String msgUuidOffline = "§7Offline UUID of %s: §f%s §7- %s";
    public String msgUuidMojang = "§7Minecraft account: §f%s §7- %s";
    public String msgUuidMojangNone = "§7Minecraft account: §8none with this name";
    public String msgUuidData = "§aplayer saved on %s";
    public String msgUuidNoData = "§8no player saved";
    public String msgUuidHint = "§7The offline UUID depends on the exact case of the name you type. To change the UUID the account plays with: §6/directauth uuid %s <offline|mojang|<uuid>>";
    public String msgAdminUuidChanged = "§a✓ %s now plays with UUID %s. Their next join loads the player saved under it (no player data was moved).";
    public String msgAdminUuidLists = "§7Now under the new UUID: %s.";
    public String txtUuidWhitelist = "whitelist entry";
    public String txtUuidOperator = "operator entry";
    public String txtUuidBan = "ban (the old UUID stays banned too)";
    public String msgAdminUuidUnchanged = "§e%s already plays with UUID %s.";
    public String msgAdminUuidNoData = "§eThere is no player saved under %s: %s will start as a new player. Their previous player is still saved under %s; set that UUID again to go back.";
    public String errAdminUuidInUse = "§cUUID %s is already used by the account %s.";
    public String errAdminUuidInvalid = "§c%s is not a valid UUID. Use offline, mojang or a UUID like 069a79f4-44e9-4726-a5be-fca90e38aaf5.";
    public String msgAdminUuidKick = "§eAn administrator changed which player your account uses.\n§ePlease rejoin.";
    public String msgOnlineChoice = "§eYour Minecraft account already has a player in this world (saved on %s). Which player do you want to use from your next join? The other one stays saved: nothing is deleted.";
    public String btnOnlineChoiceMojang = "§b[My Minecraft account's player]";
    public String btnOnlineChoiceCurrent = "§a[My current player]";
    public String msgOnlineChoiceHint = "§7Click one, or type §6/directauth confirm mojang§7 or §6/directauth confirm current§7.";
    public String msgOnlineMojangPlayerKick = "§a✓ Online Mode enabled.\n§eRejoin to play with your Minecraft account's player.";
    public String errOnlineUuidInUse = "§cYour Minecraft account's player is already used by the account %s. Ask an administrator.";
    public String errChooseOption = "§cChoose an option: %s";
    public String msgUuidCaseNote = "(if they join with the name exactly as you typed it)";
    public String msgConfirmOption = "§6/directauth confirm %s";
    public String msgUuidPending = "§7From their next join verified by Mojang: §f%s §7(chosen in /online)";

    // --- Two-step verification (/2fa) ---
    public String msgTwoFactorCodeRequest = "§eThis account has two-step verification. Type the 6-digit code from your authenticator app in the chat, or use §a/2fa <code>§e.";
    public String msgTwoFactorReminder = "§cType the code from your authenticator app: /2fa <code>";
    public String errTwoFactorWrongCode = "§cWrong code (%d/%d attempts).";
    public String errTwoFactorWrongCodeSimple = "§cWrong code.";
    public String errTwoFactorCodeFormat = "§cThe code has 6 digits, for example §e/2fa 123456";
    public String errTwoFactorCodeUsed = "§cThat code was already used. Wait for the next one in your app.";
    // Mientras se ve el QR: una línea corta cada uno (sin partirse con el ancho del chat por defecto)
    public String msgTwoFactorScanTypeCode = "§eScan the map with your app and type the code in chat.";
    public String msgTwoFactorScanRequired = "§eVerification required to play: scan the map, type the code.";
    public String msgTwoFactorScanRequiredOps = "§eRequired for operators: scan the map and type the code.";
    public String msgTwoFactorEnabled = "§a✓ Two-step verification enabled. From now on, after /login you will be asked for a code from your app.\n§7If you lose your phone, an administrator can turn it off.";
    public String msgTwoFactorStatusOn = "§aTwo-step verification is on for your account. To turn it off: §e/2fa off <code>";
    public String msgTwoFactorDisabled = "§eTwo-step verification disabled. Your account is protected by your password only.";
    public String errTwoFactorNotEnabled = "§cTwo-step verification is not on for your account. Use §e/2fa§c to set it up.";
    public String msgTwoFactorRequired = "§eThis server requires two-step verification. Set it up to start playing.";
    public String msgTwoFactorSetupReminder = "§cSet up two-step verification: scan the map and type /2fa <code>";
    public String errTwoFactorDisabledOnServer = "§cTwo-step verification is turned off on this server.";
    public String errTwoFactorRequiredOnServer = "§cThis server requires two-step verification: it cannot be turned off.";
    public String msgTwoFactorMissedMojang = "§c⚠ On %s someone joined with your Minecraft account but did not pass two-step verification. If it wasn't you, your Minecraft session may have been stolen: change your Microsoft account password and sign out of all devices.";
    public String errTwoFactorNothingPending = "§cThere is no code to enter. Use §e/2fa§c to set up two-step verification.";
    public String msgTwoFactorMissed = "§c⚠ On %s someone typed your password correctly but did not pass two-step verification. If it wasn't you, change your password now with §e/changepassword§c.";
    public String msgTwoFactorDisabledByAdmin = "§eAn administrator turned off two-step verification for your account.";
    public String msgOpNoTwoFactor = "§eYou are an operator: protect your account with two-step verification using §a/2fa§e.";
    public String msgConfirmCodeRequest = "§e⚠️ Confirmation Required!\n§7You are about to perform a sensitive action.\n§7Type §6/directauth confirm <code>§7 with the code from your authenticator app to proceed.";
    public String msgTwoFactorSetupRaceKick = "§eTwo-step verification was just turned on for this account from another connection.\n§ePlease rejoin and log in.";
    public String txtTwoFactorMapName ="Two-step verification";
    // Subrayado y entre corchetes, para que se vea que hay algo al pasar el ratón. Una línea corta
    public String btnTwoFactorCopyKey = "[Can't scan? Click to copy the key, hover to see it]";
    public String txtTwoFactorCopyKeyHover = "Click to copy the key, then add it by hand in your app";
    public String errAdminUsage2fa = "§cUsage: /directauth 2fa <user> [off]";
    public String msgAdmin2faOn = "§a%s has two-step verification enabled. To turn it off: §6/directauth 2fa %s off";
    public String msgAdmin2faOff = "§7%s does not have two-step verification.";
    public String msgAdmin2faDisabled = "§a✓ Two-step verification disabled for %s.";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Formats a (possibly admin-edited) message template, falling back to the raw template
     * if it contains an invalid format specifier (e.g. a stray '%'). This prevents a typo
     * in a language file from throwing an exception in the middle of a command.
     */
    public static String format(String template, Object... args) {
        try {
            return String.format(template, args);
        } catch (java.util.IllegalFormatException e) {
            com.marcp.directauth.DirectAuth.LOGGER.warn(
                "DirectAuth: malformed format string in language file: {}", template);
            return template;
        }
    }

    public static LangConfig load(Path langPath, String language) {
        if (Files.exists(langPath)) {
            try (Reader reader = Files.newBufferedReader(langPath)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                JsonObject fileJson = (parsed != null && parsed.isJsonObject())
                        ? parsed.getAsJsonObject() : new JsonObject();

                // Start from the correct defaults for this language, then overlay the on-disk
                // values. This guarantees keys added in a mod update appear in the right
                // language instead of falling back to the English field defaults.
                LangConfig base = new LangConfig();
                base.setDefaults(language);
                JsonObject merged = GSON.toJsonTree(base).getAsJsonObject();
                for (Map.Entry<String, JsonElement> entry : fileJson.entrySet()) {
                    merged.add(entry.getKey(), entry.getValue());
                }

                LangConfig config = GSON.fromJson(merged, LangConfig.class);
                config.save(langPath); // persist any newly added keys
                return config;
            } catch (Exception e) {
                System.err.println("DirectAuth: Error loading lang config: " + e.getMessage());
                LangConfig config = new LangConfig();
                config.setDefaults(language);
                return config;
            }
        } else {
            LangConfig config = new LangConfig();
            config.setDefaults(language);
            config.save(langPath);
            return config;
        }
    }

    public void setDefaults(String language) {
        if ("es".equalsIgnoreCase(language)) {
            // --- General Messages ---
            msgWelcome = "§e¡Bienvenido! Usa §a/register <contraseña>§e para crear tu cuenta.";
            msgLoginRequest = "§eUsa §a/login <contraseña>§e para autenticarte.";
            msgAuthReminder = "§cDebes autenticarte: /register <contraseña> o /login <contraseña>";
            errNotPlayer = "Solo los jugadores pueden usar este comando.";
            errInternal = "§cSe produjo un error interno. Inténtalo de nuevo más tarde.";
            errOperationPending = "§cEspera, tu petición anterior todavía se está procesando.";

            // --- Registration Messages ---
            errAlreadyRegistered = "§cYa tienes una cuenta. Usa §e/login <contraseña>";
            errPasswordTooShort = "§cLa contraseña debe tener al menos %d caracteres.";
            errPasswordTooLong = "§cLa contraseña no puede tener más de %d caracteres.";
            msgRegistered = "§a✓ Cuenta registrada exitosamente.";
            msgPremiumEnableHint = "§7¿Tienes una cuenta de Minecraft premium? Usa §b/online§7 para activar el auto-login.";
            errRegistrationCooldown = "§cPor favor, espera un momento antes de registrarte.";
            errIpLimitReached = "§cSe ha alcanzado el límite de registros para esta dirección IP.";
            errCharacterTaken = "§cEste personaje pertenece ahora a otra cuenta.\n§eSi es tuyo, habla con un administrador.";

            // --- Login Messages ---
            errNotRegistered = "§cNo tienes una cuenta. Usa §e/register <contraseña>";
            errAlreadyAuthenticated = "§eYa estás autenticado.";
            errCooldown = "§cPor favor espera unos segundos antes de intentar de nuevo.";
            errMaxAttempts = "§cDemasiados intentos fallidos. Inténtalo de nuevo más tarde.";
            msgAuthenticated = "§a✓ Autenticado exitosamente.";
            errWrongPassword = "§cContraseña incorrecta (%d/%d intentos).";
            errWrongPasswordSimple = "§cContraseña incorrecta.";
            msgTimeout = "§cTiempo de espera agotado.\n§7Por favor autentícate más rápido la próxima vez.";

            // --- Online Mode (formerly Premium) Messages ---
            msgPremiumHint = "§7¿Cuenta original? Usa §b/online§7 después de entrar.";
            msgAutoLogin = "§a✓ Autenticado automáticamente (Modo Online).";
            msgPremiumError = "§cError de Autenticación\n§7Esta cuenta está en Modo Online,\n§7pero tu UUID no coincide.\n§7Si eres el dueño, contacta a un administrador.";
            errNotAuthenticated = "§cDebes autenticarte primero.";
            errUserNotFound = "§cError: Cuenta no encontrada.";
            msgAlreadyPremium = "§eTu cuenta ya está en Modo Online.";
            msgVerifying = "§eVerificando cuenta con Mojang...";
            errMojangNotFound = "§cNo se encontró una cuenta de Minecraft pagada con este nombre.";
            errMojangUnavailable = "§cNo se pudo contactar con los servidores de Mojang. Inténtalo de nuevo más tarde.";
            msgMojangHint = "§7Asegúrate de estar usando una cuenta legítima de Minecraft.";
            errUUIDMismatch = "§cTu UUID no coincide con la cuenta de Mojang.";
            msgSessionHint = "§7Estás usando una sesión offline.";
            msgPremiumEnabled = "§a✓ Modo Online activado. A partir de la próxima vez que entres, se iniciará sesión automáticamente con tu cuenta de Minecraft.";
            msgAutoLoginHint = "§7El auto-login está activado para esta cuenta.";
            msgOnlineModeKeepsData = "§eTu inventario, tu progreso y los datos de las mods se quedan como están: el Modo Online solo cambia cómo entras (automáticamente, con tu cuenta de Minecraft, en vez de con contraseña).";

            // --- Admin Messages ---
            msgPremiumWarning = "§c¡ADVERTENCIA! §7Estás a punto de activar el Modo Online.\n§7Si no eres dueño de esta cuenta, §cperderás el acceso.\n§7Escribe §b/online <tu_contraseña> §7para confirmar.";
            msgAdminPremiumUpdated = "§aEstado de Modo Online actualizado para %s: %s";
            errAdminUserNotFound = "§cEl usuario %s no existe en la base de datos.";
            errAdminUsage = "§cUso: /directauth online <usuario> <true|false>";
            errAdminUsageReset = "§cUso: /directauth resetpass <usuario> <nueva_contraseña>";
            errAdminUsageUnregister = "§cUso: /directauth unregister <usuario>";
            msgConfigReloaded = "§a✓ Configuración de DirectAuth recargada.";
            errConfigReloadFailed = "§cNo se pudo leer DirectAuth-config.json (consulta el log del servidor). Se mantiene la configuración anterior.";
            errAdminEnableNeedsPlayer = "§c%s debe estar conectado y con la sesión iniciada para activar su Modo Online: la cuenta conserva la UUID con la que juega, y esta depende de las mayúsculas exactas de su nombre.";
            msgAdminPasswordResetKick = "§eUn administrador ha restablecido tu contraseña.\n§eVuelve a entrar e inicia sesión con la nueva.";
            msgLangReset = "§a✓ Archivos de idioma integrados de DirectAuth (Inglés/Español) restablecidos a los valores por defecto.";

            // --- Restriction Messages ---
            msgNoDrop = "§cNo puedes soltar objetos antes de autenticarte.";
            msgUseCommands = "§cPor favor usa los comandos para autenticarte primero.";
            // --- Nuevas Traducciones ---
            msgConfirmRequest = "§e⚠️ ¡Confirmación Requerida!\n§7Estás a punto de realizar una acción delicada.\n§7Escribe §6/directauth confirm§7 para proceder.";
            msgPasswordChanged = "§a✓ Contraseña actualizada correctamente.";
            msgPasswordChangedElsewhere = "§eSe ha cambiado la contraseña de esta cuenta.\n§eVuelve a entrar e inicia sesión de nuevo.";
            msgAccountDeleted = "§cTu cuenta ha sido eliminada.";
            errOldPasswordWrong = "§cLa contraseña antigua es incorrecta.";
            errNoPendingAction = "§cNo tienes ninguna acción pendiente de confirmar.";
            msgActionExpired = "§cLa solicitud de confirmación ha caducado.";
            
            msgAdminResetSuccess = "§aContraseña restablecida para el usuario %s.";
            msgAdminUnregisterSuccess = "§aEl usuario %s ha sido eliminado de la base de datos.";
            
            // --- Account UUID (/directauth uuid, choice in /online) ---
            errAdminUsageUuid = "§cUso: /directauth uuid <usuario> [offline|mojang|<uuid>]";
            msgUuidHeader = "§eUUIDs de %s:";
            msgUuidNotRegistered = "§7%s todavía no tiene cuenta.";
            msgUuidPlaysWith = "§7Juega con: §f%s";
            msgUuidPlaysWithLogin = "§7Juega con: §fla UUID offline del nombre con el que entra";
            msgUuidOffline = "§7UUID offline de %s: §f%s §7- %s";
            msgUuidMojang = "§7Cuenta de Minecraft: §f%s §7- %s";
            msgUuidMojangNone = "§7Cuenta de Minecraft: §8ninguna con este nombre";
            msgUuidData = "§ajugador guardado el %s";
            msgUuidNoData = "§8ningún jugador guardado";
            msgUuidHint = "§7La UUID offline depende de las mayúsculas exactas del nombre que escribas. Para cambiar la UUID con la que juega la cuenta: §6/directauth uuid %s <offline|mojang|<uuid>>";
            msgAdminUuidChanged = "§a✓ %s juega ahora con la UUID %s. La próxima vez que entre cargará el jugador guardado con ella (no se han movido datos de jugador).";
            msgAdminUuidLists = "§7Ahora con la UUID nueva: %s.";
            txtUuidWhitelist = "entrada en la lista blanca";
            txtUuidOperator = "entrada de operador";
            txtUuidBan = "baneo (la UUID anterior también sigue baneada)";
            msgAdminUuidUnchanged = "§e%s ya juega con la UUID %s.";
            msgAdminUuidNoData = "§eNo hay ningún jugador guardado con %s: %s empezará como un jugador nuevo. Su jugador anterior sigue guardado con %s; vuelve a ponerle esa UUID para deshacerlo.";
            errAdminUuidInUse = "§cLa UUID %s ya la usa la cuenta %s.";
            errAdminUuidInvalid = "§c%s no es una UUID válida. Usa offline, mojang o una UUID como 069a79f4-44e9-4726-a5be-fca90e38aaf5.";
            msgAdminUuidKick = "§eUn administrador ha cambiado el jugador que usa tu cuenta.\n§eVuelve a entrar.";
            msgOnlineChoice = "§eTu cuenta de Minecraft ya tiene un jugador en este mundo (guardado el %s). ¿Con qué jugador quieres entrar a partir de ahora? El otro se queda guardado: no se borra nada.";
            btnOnlineChoiceMojang = "§b[El jugador de mi cuenta de Minecraft]";
            btnOnlineChoiceCurrent = "§a[Mi jugador actual]";
            msgOnlineChoiceHint = "§7Haz clic en uno, o escribe §6/directauth confirm mojang§7 o §6/directauth confirm current§7.";
            msgOnlineMojangPlayerKick = "§a✓ Modo Online activado.\n§eVuelve a entrar para jugar con el jugador de tu cuenta de Minecraft.";
            errOnlineUuidInUse = "§cEl jugador de tu cuenta de Minecraft ya lo usa la cuenta %s. Pide ayuda a un administrador.";
            errChooseOption = "§cElige una opción: %s";
            msgUuidCaseNote = "(si entra con el nombre exactamente como lo has escrito)";
            msgConfirmOption = "§6/directauth confirm %s";
            msgUuidPending = "§7Desde su próxima entrada verificada por Mojang: §f%s §7(elegida en /online)";

            // --- Verificación en dos pasos (/2fa) ---
            msgTwoFactorCodeRequest = "§eEsta cuenta tiene verificación en dos pasos. Escribe en el chat el código de 6 dígitos de tu app de autenticación, o usa §a/2fa <código>§e.";
            msgTwoFactorReminder = "§cEscribe el código de tu app de autenticación: /2fa <código>";
            errTwoFactorWrongCode = "§cCódigo incorrecto (%d/%d intentos).";
            errTwoFactorWrongCodeSimple = "§cCódigo incorrecto.";
            errTwoFactorCodeFormat = "§cEl código tiene 6 dígitos, por ejemplo §e/2fa 123456";
            errTwoFactorCodeUsed = "§cEse código ya se ha usado. Espera al siguiente en tu app.";
            msgTwoFactorScanTypeCode = "§eEscanea el mapa con tu app y escribe el código en el chat.";
            msgTwoFactorScanRequired = "§eVerificación obligatoria: escanea el mapa y escribe el código.";
            msgTwoFactorScanRequiredOps = "§eExigida a operadores: escanea el mapa y escribe el código.";
            msgTwoFactorEnabled = "§a✓ Verificación en dos pasos activada. A partir de ahora, después de /login se te pedirá un código de tu app.\n§7Si pierdes el móvil, un administrador puede desactivarla.";
            msgTwoFactorStatusOn = "§aTu cuenta tiene la verificación en dos pasos activada. Para desactivarla: §e/2fa off <código>";
            msgTwoFactorDisabled = "§eVerificación en dos pasos desactivada. Tu cuenta queda protegida solo por tu contraseña.";
            errTwoFactorNotEnabled = "§cTu cuenta no tiene la verificación en dos pasos. Usa §e/2fa§c para activarla.";
            msgTwoFactorRequired = "§eEste servidor exige la verificación en dos pasos. Actívala para empezar a jugar.";
            msgTwoFactorSetupReminder = "§cActiva la verificación en dos pasos: escanea el mapa y escribe /2fa <código>";
            errTwoFactorDisabledOnServer = "§cLa verificación en dos pasos está desactivada en este servidor.";
            errTwoFactorRequiredOnServer = "§cEste servidor exige la verificación en dos pasos: no se puede desactivar.";
            msgTwoFactorMissedMojang = "§c⚠ El %s alguien entró con tu cuenta de Minecraft, pero no pasó la verificación en dos pasos. Si no fuiste tú, puede que te hayan robado la sesión de Minecraft: cambia la contraseña de tu cuenta Microsoft y cierra la sesión en todos los dispositivos.";
            errTwoFactorNothingPending = "§cNo hay ningún código que introducir. Usa §e/2fa§c para activar la verificación en dos pasos.";
            msgTwoFactorMissed = "§c⚠ El %s alguien escribió bien tu contraseña, pero no pasó la verificación en dos pasos. Si no fuiste tú, cámbiala ahora con §e/changepassword§c.";
            msgTwoFactorDisabledByAdmin = "§eUn administrador ha desactivado la verificación en dos pasos de tu cuenta.";
            msgOpNoTwoFactor = "§eEres operador: protege tu cuenta con la verificación en dos pasos usando §a/2fa§e.";
            msgConfirmCodeRequest = "§e⚠️ ¡Confirmación Requerida!\n§7Estás a punto de realizar una acción delicada.\n§7Escribe §6/directauth confirm <código>§7 con el código de tu app de autenticación para proceder.";
            msgTwoFactorSetupRaceKick = "§eSe acaba de activar la verificación en dos pasos de esta cuenta desde otra conexión.\n§eVuelve a entrar e inicia sesión.";
            txtTwoFactorMapName ="Verificación en dos pasos";
            btnTwoFactorCopyKey = "[Copiar la clave (pasa el ratón por aquí para verla)]";
            txtTwoFactorCopyKeyHover = "Haz clic para copiar la clave y añádela a mano en tu app";
            errAdminUsage2fa = "§cUso: /directauth 2fa <usuario> [off]";
            msgAdmin2faOn = "§a%s tiene la verificación en dos pasos activada. Para desactivarla: §6/directauth 2fa %s off";
            msgAdmin2faOff = "§7%s no tiene la verificación en dos pasos.";
            msgAdmin2faDisabled = "§a✓ Verificación en dos pasos desactivada para %s.";

            // --- Session Messages ---
            msgSessionRestored = "§aBienvenido de nuevo. Sesión restaurada automáticamente.";
            msgLogoutSuccess = "§cHas cerrado sesión correctamente.";
        }
    }

    public void save(Path langPath) {
        try {
            Files.createDirectories(langPath.getParent());
            try (Writer writer = Files.newBufferedWriter(langPath)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            System.err.println("Error saving lang config: " + e.getMessage());
        }
    }
}
