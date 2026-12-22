/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.sensi;

import com.powsybl.commons.PowsyblException;
import com.powsybl.iidm.network.Network;
import com.powsybl.openloadflow.NetworkCache;
import com.powsybl.sensitivity.DefaultSensitivityAnalysisContext;
import com.powsybl.sensitivity.SensitivityAnalysisParameters;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What is kept from one sensitivity analysis to the next one when the caller asks for it explicitly: the same thing
 * as with the {@code networkCacheEnabled} parameter (an entry of the {@link NetworkCache}), except that it is owned by
 * the context instead of being kept by the cache for the network. It is created by the first analysis and released
 * when the context is closed.
 *
 * <p>Only DC analyses keep something: an AC analysis on a context is the same as an analysis on the network.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
public class OpenSensitivityAnalysisContext extends DefaultSensitivityAnalysisContext {

    private NetworkCache.Entry<NetworkCache.DcSensiInput, NetworkCache.DcSensiValue> dcSensiEntry;

    private final AtomicBoolean running = new AtomicBoolean();

    public OpenSensitivityAnalysisContext(Network network, String workingVariantId, SensitivityAnalysisParameters parameters) {
        super(network, workingVariantId, parameters);
    }

    /**
     * Starts an analysis on the context, to be ended by {@link #endAnalysis()}: only one at a time.
     */
    void beginAnalysis() {
        if (!running.compareAndSet(false, true)) {
            throw new PowsyblException("A sensitivity analysis is already running on this context");
        }
        if (isClosed()) {
            running.set(false);
            throw new PowsyblException("Sensitivity analysis context is closed");
        }
    }

    void endAnalysis() {
        running.set(false);
    }

    /**
     * The cache entry of a DC analysis: the one of the previous analysis if it can be used with this input.
     */
    NetworkCache.Entry<NetworkCache.DcSensiInput, NetworkCache.DcSensiValue> getDcSensiEntry(Network network, NetworkCache.DcSensiInput input) {
        dcSensiEntry = NetworkCache.DC_SENSI_INSTANCE.renew(dcSensiEntry, network, input);
        return dcSensiEntry;
    }

    NetworkCache.Entry<NetworkCache.DcSensiInput, NetworkCache.DcSensiValue> getDcSensiEntry() {
        return dcSensiEntry;
    }

    /**
     * True if something is kept for the next analysis.
     */
    public boolean hasCachedNetworks() {
        return dcSensiEntry != null && dcSensiEntry.getValues() != null;
    }

    @Override
    public void close() {
        if (running.get()) {
            throw new PowsyblException("A sensitivity analysis is running on this context");
        }
        if (dcSensiEntry != null) {
            dcSensiEntry.close();
            dcSensiEntry = null;
        }
        super.close();
    }
}
