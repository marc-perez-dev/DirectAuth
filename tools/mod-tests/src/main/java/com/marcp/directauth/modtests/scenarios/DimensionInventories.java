package com.marcp.directauth.modtests.scenarios;

import com.marcp.directauth.modtests.ClientDriver;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mods que dan a cada dimensión su propio inventario y lo cambian con el evento de cambio de
 * dimensión: quien sale en otra dimensión y vuelve a entrar por la jaula (que está en el Overworld)
 * conserva los dos, entre lo que entre en medio. run.js comprueba además lo que recibió el cliente
 * en la jaula ("capture" en mods.json, con este mismo sitio).
 */
abstract class DimensionInventories implements Scenario {
    private static final Pattern NUMBER = Pattern.compile("(\\d+)");
    private static final String OVERWORLD = "minecraft:overworld";
    // El sitio donde sale, en las dos dimensiones (el "capture" de mods.json lo repite)
    private static final String PLACE = "1234.5 101 -5678.5";
    private static final String HOME = "diamond=5 stick=0 apple=0";
    private static final String AWAY = "diamond=0 stick=3 apple=7";

    /** Lo que pasa entre que el dueño sale y vuelve a entrar. */
    private enum Between { NOTHING, IMPOSTOR, TWO_IMPOSTORS, CRASH_IN_JAIL, STOP_IN_JAIL }

    /** La dimensión con otro inventario. */
    protected String other() {
        return "minecraft:the_end";
    }

    /** Preparación por RCON con el jugador ya registrado, en el Overworld. */
    protected void prepare(ClientDriver d) throws Exception {
    }

    /** Preparación con el jugador ya en la otra dimensión. */
    protected void prepareInside(ClientDriver d) throws Exception {
    }

    @Override
    public void run(ClientDriver d) throws Exception {
        Scenario.registerNew(d);
        prepare(d);
        for (String dimension : new String[] {OVERWORLD, other()}) {
            d.rcon("execute in " + dimension + " run forceload add 1234 -5679");
            d.sleep(3000);
            d.rcon("execute in " + dimension + " run fill 1230 101 -5683 1238 104 -5675 minecraft:air");
            d.rcon("execute in " + dimension + " run fill 1230 100 -5683 1238 100 -5675 minecraft:obsidian");
        }
        travel(d, other());
        prepareInside(d);
        for (Between between : Between.values()) cycle(d, between);
        d.disconnect();
    }

    private void cycle(ClientDriver d, Between between) throws Exception {
        String name = between.name().toLowerCase().replace('_', ' ') + ": ";
        String player = player(d);
        // Overworld: 5 diamantes. La otra dimensión: 3 palos de una visita anterior y 7 manzanas de
        // la última, la que acaba saliendo del servidor
        travel(d, other());
        d.rcon("clear " + player);
        travel(d, OVERWORLD);
        d.rcon("clear " + player);
        d.rcon("give " + player + " minecraft:diamond 5");
        travel(d, other());
        d.rcon("give " + player + " minecraft:stick 3");
        travel(d, OVERWORLD);
        d.require(name + "(setup) the overworld has its own inventory", inventory(d).equals(HOME), inventory(d));
        travel(d, other());
        d.rcon("give " + player + " minecraft:apple 7");
        d.require(name + "(setup) the other dimension has its own inventory", inventory(d).equals(AWAY), inventory(d));

        Scenario.logout(d);
        d.sleep(1500);
        for (int i = 0; i < (between == Between.IMPOSTOR ? 1 : between == Between.TWO_IMPOSTORS ? 2 : 0); i++) {
            Scenario.joinJailed(d);
            d.sleep(3000);
            d.disconnect();
            d.sleep(1500);
        }
        Scenario.joinJailed(d);
        d.sleep(2000);
        if (between == Between.CRASH_IN_JAIL || between == Between.STOP_IN_JAIL) {
            d.restartServer(between == Between.CRASH_IN_JAIL);
            Scenario.joinJailed(d);
            d.sleep(2000);
        }
        d.check(name + "jailed at overworld spawn", where(d).contains(OVERWORLD) && !where(d).contains("1234"), where(d));
        Scenario.login(d);
        d.sleep(2000);
        d.check(name + "back where they left", where(d).contains(other()) && where(d).contains("1234.5") && where(d).contains("-5678.5"), where(d));
        d.check(name + "the other dimension's inventory is intact", inventory(d).equals(AWAY), "expected " + AWAY + ", got " + inventory(d));
        travel(d, OVERWORLD);
        d.check(name + "the overworld inventory is intact", inventory(d).equals(HOME), "expected " + HOME + ", got " + inventory(d));
    }

    private static String player(ClientDriver d) {
        return d.mc().getUser().getName();
    }

    private static void travel(ClientDriver d, String dimension) throws Exception {
        d.rcon("execute in " + dimension + " run tp " + player(d) + " " + PLACE);
        d.sleep(2000);
    }

    private static String where(ClientDriver d) throws Exception {
        return data(d, "Dimension") + " " + data(d, "Pos");
    }

    private static String data(ClientDriver d, String path) throws Exception {
        return d.rcon("data get entity " + player(d) + " " + path).replaceAll(".*data: ", "").trim();
    }

    /** "/clear jugador objeto 0" solo cuenta; si no hay ninguno responde con un error sin número. */
    private static String inventory(ClientDriver d) throws Exception {
        StringBuilder b = new StringBuilder();
        for (String item : new String[] {"diamond", "stick", "apple"}) {
            Matcher m = NUMBER.matcher(d.rcon("clear " + player(d) + " minecraft:" + item + " 0"));
            if (b.length() > 0) b.append(' ');
            b.append(item).append('=').append(m.find() ? m.group(1) : "0");
        }
        return b.toString();
    }
}
