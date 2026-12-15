/**
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.network.util;

import com.powsybl.commons.PowsyblException;
import com.powsybl.iidm.network.Network;
import com.powsybl.iidm.network.test.EurostagTutorialExample1Factory;
import com.powsybl.openloadflow.network.FirstSlackBusSelector;
import com.powsybl.openloadflow.network.LfBus;
import com.powsybl.openloadflow.network.LfNetwork;
import com.powsybl.openloadflow.network.impl.Networks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
class PreviousValueVoltageInitializerTest {

    @Test
    void testBusWithoutPreviousVoltageStartsFromTheNearestBusWithVoltage() {
        Network network = EurostagTutorialExample1Factory.create();
        LfNetwork lfNetwork = Networks.load(network, new FirstSlackBusSelector()).getFirst();
        for (LfBus bus : lfNetwork.getBuses()) {
            bus.setV(1.05);
            bus.setAngle(-0.3);
        }
        LfBus nhv2 = lfNetwork.getBusById("VLHV2_0");
        nhv2.setV(0.97);
        nhv2.setAngle(-0.5);
        // the load bus and its transformer were out of the main component
        LfBus nload = lfNetwork.getBusById("VLLOAD_0");
        nload.setV(Double.NaN);
        nload.setAngle(Double.NaN);

        PreviousValueVoltageInitializer initializer = new PreviousValueVoltageInitializer(true);
        assertEquals(0.97, initializer.getMagnitude(nload), 1e-12);
        assertEquals(-0.5, initializer.getAngle(nload), 1e-12);
        assertEquals(1.05, initializer.getMagnitude(lfNetwork.getBusById("VLHV1_0")), 1e-12);

        // no neighbour with a voltage: uniform values
        for (LfBus bus : lfNetwork.getBuses()) {
            bus.setV(Double.NaN);
            bus.setAngle(Double.NaN);
        }
        assertEquals(1d, initializer.getMagnitude(nload), 1e-12);
        assertEquals(0d, initializer.getAngle(nload), 1e-12);

        PreviousValueVoltageInitializer strictInitializer = new PreviousValueVoltageInitializer();
        assertThrows(PowsyblException.class, () -> strictInitializer.getMagnitude(nload));
    }
}
