/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.sensi;

import com.powsybl.commons.PowsyblException;
import com.powsybl.contingency.Contingency;
import com.powsybl.iidm.network.Network;
import com.powsybl.iidm.network.VariantManagerConstants;
import com.powsybl.iidm.network.test.EurostagTutorialExample1Factory;
import com.powsybl.openloadflow.CommonTestConfig;
import com.powsybl.openloadflow.NetworkCache;
import com.powsybl.openloadflow.OpenLoadFlowParameters;
import com.powsybl.openloadflow.network.EurostagFactory;
import com.powsybl.sensitivity.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Sensitivity analyses on a context created by the caller, which keeps the LF networks instead of the network cache.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
class DcSensitivityAnalysisContextTest extends AbstractSensitivityAnalysisTest {

    private Network network;

    private SensitivityAnalysisParameters sensiParameters;

    private List<SensitivityFactor> factors;

    DcSensitivityAnalysisContextTest(CommonTestConfig commonTestConfig) {
        super(commonTestConfig);
    }

    @BeforeEach
    void setUpNetwork() {
        NetworkCache.DC_SENSI_INSTANCE.clear();
        network = EurostagFactory.fix(EurostagTutorialExample1Factory.create());
        runAcLf(network);
        sensiParameters = createParameters(true, "VLLOAD_0");
        factors = createFactorMatrix(network.getGeneratorStream().toList(), network.getLineStream().collect(Collectors.toList()));
    }

    private static void assertSameValues(SensitivityAnalysisResult expected, SensitivityAnalysisResult actual) {
        assertEquals(expected.getValues().size(), actual.getValues().size());
        for (int i = 0; i < expected.getValues().size(); i++) {
            SensitivityValue expectedValue = expected.getValues().get(i);
            SensitivityValue actualValue = actual.getValues().get(i);
            assertEquals(expectedValue.getFactorIndex(), actualValue.getFactorIndex());
            assertEquals(expectedValue.getContingencyIndex(), actualValue.getContingencyIndex());
            assertEquals(expectedValue.getValue(), actualValue.getValue(), 1e-9);
            assertEquals(expectedValue.getFunctionReference(), actualValue.getFunctionReference(), 1e-9);
        }
    }

    @Test
    void testAnalysesOnContext() {
        SensitivityAnalysisRunParameters runParameters = new SensitivityAnalysisRunParameters()
                .setParameters(sensiParameters);
        SensitivityAnalysisRunParameters runParametersWithContingency = new SensitivityAnalysisRunParameters()
                .setParameters(sensiParameters)
                .setContingencies(List.of(Contingency.line("NHV1_NHV2_2")));
        SensitivityAnalysisResult expected = sensiRunner.run(network, factors, runParameters);
        SensitivityAnalysisResult expectedWithContingency = sensiRunner.run(network, factors, runParametersWithContingency);

        SensitivityAnalysisContext context = sensiRunner.createContext(network, sensiParameters);
        OpenSensitivityAnalysisContext openContext = assertInstanceOf(OpenSensitivityAnalysisContext.class, context);
        assertSame(network, context.getNetwork());
        assertEquals(VariantManagerConstants.INITIAL_VARIANT_ID, context.getWorkingVariantId());
        // nothing is prepared before the first analysis
        assertFalse(openContext.hasCachedNetworks());

        assertSameValues(expected, sensiRunner.run(context, factors, runParameters));
        assertTrue(openContext.hasCachedNetworks());
        NetworkCache.DcSensiValue value = openContext.getDcSensiEntry().getValues().getFirst();

        // other analyses, with or without contingency, on the LF network of the first one
        assertSameValues(expectedWithContingency, sensiRunner.run(context, factors, runParametersWithContingency));
        assertSame(value, openContext.getDcSensiEntry().getValues().getFirst());
        assertEquals(1, sensiRunner.run(context, factors.subList(0, 1), runParameters).getValues().size());
        assertSameValues(expected, sensiRunner.run(context, factors, runParameters));
        assertSame(value, openContext.getDcSensiEntry().getValues().getFirst());

        // what is kept is owned by the context, the network cache is not used
        assertEquals(0, NetworkCache.DC_SENSI_INSTANCE.getEntryCount());

        context.close();
        assertTrue(context.isClosed());
        assertFalse(openContext.hasCachedNetworks());
        assertNull(openContext.getDcSensiEntry());
        context.close();
        CompletionException e = assertThrows(CompletionException.class, () -> sensiProvider.run(context, new SensitivityFactorModelReader(factors, network),
                new SensitivityResultModelWriter(List.of(), List.of()), runParameters).join());
        assertEquals("Sensitivity analysis context is closed", e.getCause().getMessage());
    }

    @Test
    void testParametersChange() {
        SensitivityAnalysisRunParameters runParameters = new SensitivityAnalysisRunParameters()
                .setParameters(sensiParameters);
        try (SensitivityAnalysisContext context = sensiRunner.createContext(network, sensiParameters)) {
            OpenSensitivityAnalysisContext openContext = (OpenSensitivityAnalysisContext) context;
            SensitivityAnalysisResult result = sensiRunner.run(context, factors, runParameters);
            var entry = openContext.getDcSensiEntry();

            // other load flow parameters: what has been kept is released and created again
            OpenLoadFlowParameters.get(sensiParameters.getLoadFlowParameters()).setNetworkVariantPoolSize(30);
            assertSameValues(result, sensiRunner.run(context, factors, runParameters));
            assertNotSame(entry, openContext.getDcSensiEntry());
            assertNull(entry.getValues());
            assertTrue(openContext.hasCachedNetworks());
        }
    }

    @Test
    void testContextAndNetworkCache() {
        // the context wins over the network cache parameter
        OpenLoadFlowParameters.get(sensiParameters.getLoadFlowParameters()).setNetworkCacheEnabled(true);
        SensitivityAnalysisRunParameters runParameters = new SensitivityAnalysisRunParameters()
                .setParameters(sensiParameters);
        try (SensitivityAnalysisContext context = sensiRunner.createContext(network, sensiParameters)) {
            SensitivityAnalysisResult result = sensiRunner.run(context, factors, runParameters);
            assertEquals(0, NetworkCache.DC_SENSI_INSTANCE.getEntryCount());

            // an analysis on the network uses the network cache, with its own LF networks
            assertSameValues(result, sensiRunner.run(network, factors, runParameters));
            assertEquals(1, NetworkCache.DC_SENSI_INSTANCE.getEntryCount());
            assertNotSame(NetworkCache.DC_SENSI_INSTANCE.findEntry(network).orElseThrow().getValues().getFirst(),
                    ((OpenSensitivityAnalysisContext) context).getDcSensiEntry().getValues().getFirst());
            assertSameValues(result, sensiRunner.run(context, factors, runParameters));
        }
        assertEquals(1, NetworkCache.DC_SENSI_INSTANCE.getEntryCount());
        NetworkCache.DC_SENSI_INSTANCE.clear();
    }

    @Test
    void testSeveralContexts() {
        SensitivityAnalysisRunParameters runParameters = new SensitivityAnalysisRunParameters()
                .setParameters(sensiParameters);
        try (SensitivityAnalysisContext context1 = sensiRunner.createContext(network, sensiParameters);
             SensitivityAnalysisContext context2 = sensiRunner.createContext(network, sensiParameters)) {
            SensitivityAnalysisResult result1 = sensiRunner.run(context1, factors, runParameters);
            SensitivityAnalysisResult result2 = sensiRunner.run(context2, factors, runParameters);
            assertSameValues(result1, result2);
            assertNotSame(((OpenSensitivityAnalysisContext) context1).getDcSensiEntry().getValues().getFirst(),
                    ((OpenSensitivityAnalysisContext) context2).getDcSensiEntry().getValues().getFirst());
            // closing a context does not release what the other one keeps
            context1.close();
            assertSameValues(result1, sensiRunner.run(context2, factors, runParameters));
        }
    }

    @Test
    void testConcurrentAnalysesOnContext() {
        try (OpenSensitivityAnalysisContext context = (OpenSensitivityAnalysisContext) sensiRunner.createContext(network, sensiParameters)) {
            context.beginAnalysis();
            PowsyblException e = assertThrows(PowsyblException.class, context::beginAnalysis);
            assertEquals("A sensitivity analysis is already running on this context", e.getMessage());
            e = assertThrows(PowsyblException.class, context::close);
            assertEquals("A sensitivity analysis is running on this context", e.getMessage());
            context.endAnalysis();
        }
    }

    @Test
    void testContextOfAnotherProvider() {
        SensitivityAnalysisRunParameters runParameters = new SensitivityAnalysisRunParameters()
                .setParameters(sensiParameters);
        try (SensitivityAnalysisContext context = new DefaultSensitivityAnalysisContext(network, VariantManagerConstants.INITIAL_VARIANT_ID, sensiParameters)) {
            PowsyblException e = assertThrows(PowsyblException.class, () -> sensiRunner.run(context, factors, runParameters));
            assertEquals("Sensitivity analysis context has not been created by this provider", e.getMessage());
        }
    }

    @Test
    void testAcAnalysisOnContext() {
        // nothing is kept by an AC analysis, which is the same as on the network
        SensitivityAnalysisParameters acParameters = createParameters(false, "VLLOAD_0");
        SensitivityAnalysisRunParameters runParameters = new SensitivityAnalysisRunParameters()
                .setParameters(acParameters);
        SensitivityAnalysisResult expected = sensiRunner.run(network, factors, runParameters);
        try (SensitivityAnalysisContext context = sensiRunner.createContext(network, acParameters)) {
            assertSameValues(expected, sensiRunner.run(context, factors, runParameters));
            assertFalse(((OpenSensitivityAnalysisContext) context).hasCachedNetworks());
        }
    }
}
