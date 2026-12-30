package com.marcp.directauth.modtests.scenarios;

import com.marcp.directauth.modtests.ClientDriver;

/** Dimensional Inventories, con el End en su propio grupo de dimensiones (por defecto hay uno solo). */
public class DimensionalInventories extends DimensionInventories {
    @Override
    protected void prepare(ClientDriver d) throws Exception {
        d.rcon("diminv pool other create");
        d.rcon("diminv pool other dimension minecraft:the_end assign");
    }
}
