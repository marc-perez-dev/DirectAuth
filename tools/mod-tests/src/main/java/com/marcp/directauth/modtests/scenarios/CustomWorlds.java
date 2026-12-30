package com.marcp.directauth.modtests.scenarios;

import com.marcp.directauth.modtests.ClientDriver;

/**
 * Custom Worlds: un mundo que no comparte inventario con los demás. Lo crea "serverSetup" (mods.json)
 * antes de que nadie entre: el paquete de login nombra todos los mundos, y la primera entrada, con la
 * que capture.js compara las demás, tiene que nombrarlo también.
 */
public class CustomWorlds extends DimensionInventories {
    @Override
    protected String other() {
        return "customworlds:iso";
    }

    @Override
    protected void prepareInside(ClientDriver d) throws Exception {
        d.rcon("execute as " + d.mc().getUser().getName() + " run cw config sharedinventory false");
    }
}
