/**
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.lf;

import com.powsybl.iidm.network.Network;
import com.powsybl.loadflow.LoadFlowParameters;
import com.powsybl.math.matrix.DenseMatrixFactory;
import com.powsybl.openloadflow.OpenLoadFlowParameters;
import com.powsybl.openloadflow.ac.AcLoadFlowContext;
import com.powsybl.openloadflow.ac.AcLoadFlowParameters;
import com.powsybl.openloadflow.ac.AcloadFlowEngine;
import com.powsybl.openloadflow.dc.DcLoadFlowContext;
import com.powsybl.openloadflow.dc.DcLoadFlowEngine;
import com.powsybl.openloadflow.dc.DcLoadFlowParameters;
import com.powsybl.openloadflow.graph.EvenShiloachGraphDecrementalConnectivityFactory;
import com.powsybl.openloadflow.network.FirstSlackBusSelector;
import com.powsybl.openloadflow.network.FourBusNetworkFactory;
import com.powsybl.openloadflow.network.LfNetwork;
import com.powsybl.openloadflow.network.LfNetworkParameters;
import com.powsybl.openloadflow.network.impl.Networks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A load flow context registers listeners on the network, among which the one keeping its equation system up to
 * date: none of them must stay on the network once the context is closed, otherwise the equation system stays alive,
 * and updated, as long as the network.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
class LoadFlowContextTest {

    @Test
    void testAcContextLeavesNoListenerOnTheNetwork() {
        Network network = FourBusNetworkFactory.create();
        LfNetwork lfNetwork = Networks.load(network, new FirstSlackBusSelector()).get(0);
        AcLoadFlowParameters acParameters = OpenLoadFlowParameters.createAcParameters(network, new LoadFlowParameters(), new OpenLoadFlowParameters(),
                new DenseMatrixFactory(), new EvenShiloachGraphDecrementalConnectivityFactory<>());
        int listenerCount = lfNetwork.getListeners().size();
        try (AcLoadFlowContext context = new AcLoadFlowContext(lfNetwork, acParameters)) {
            assertTrue(new AcloadFlowEngine(context).run().isSuccess());
            assertTrue(lfNetwork.getListeners().size() > listenerCount);
        }
        assertEquals(listenerCount, lfNetwork.getListeners().size());
    }

    @Test
    void testDcContextLeavesNoListenerOnTheNetwork() {
        Network network = FourBusNetworkFactory.create();
        LfNetwork lfNetwork = Networks.load(network, new FirstSlackBusSelector()).get(0);
        DcLoadFlowParameters dcParameters = new DcLoadFlowParameters()
                .setNetworkParameters(new LfNetworkParameters())
                .setMatrixFactory(new DenseMatrixFactory());
        int listenerCount = lfNetwork.getListeners().size();
        try (DcLoadFlowContext context = new DcLoadFlowContext(lfNetwork, dcParameters)) {
            assertTrue(new DcLoadFlowEngine(context).run().isSuccess());
            assertTrue(lfNetwork.getListeners().size() > listenerCount);
        }
        assertEquals(listenerCount, lfNetwork.getListeners().size());
    }
}
