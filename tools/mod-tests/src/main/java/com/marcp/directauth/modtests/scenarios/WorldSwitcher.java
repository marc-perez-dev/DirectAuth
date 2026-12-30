package com.marcp.directauth.modtests.scenarios;

/** World Switcher: un mundo creado con /wsc, con inventario propio por defecto ("serverSetup", como CustomWorlds). */
public class WorldSwitcher extends DimensionInventories {
    @Override
    protected String other() {
        return "worldswitcher:iso";
    }
}
