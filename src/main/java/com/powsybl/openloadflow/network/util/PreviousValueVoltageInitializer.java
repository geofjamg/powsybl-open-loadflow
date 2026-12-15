/**
 * Copyright (c) 2019, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.network.util;

import com.powsybl.commons.PowsyblException;
import com.powsybl.commons.report.ReportNode;
import com.powsybl.openloadflow.network.LfBranch;
import com.powsybl.openloadflow.network.LfBus;
import com.powsybl.openloadflow.network.LfDcBus;
import com.powsybl.openloadflow.network.LfNetwork;
import com.powsybl.openloadflow.util.Reports;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
public class PreviousValueVoltageInitializer implements VoltageInitializer {

    public static final String NAME = "Previous Value";

    private final UniformValueVoltageInitializer defaultVoltageInitializer = new UniformValueVoltageInitializer();

    private final boolean defaultToUniformValue;

    public PreviousValueVoltageInitializer() {
        this(false);
    }

    public PreviousValueVoltageInitializer(boolean defaultToUniformValue) {
        this.defaultToUniformValue = defaultToUniformValue;
    }

    @Override
    public void prepare(LfNetwork network, ReportNode reportNode) {
        Reports.reportVoltageInitializer(reportNode, NAME);
    }

    /**
     * A bus which has no previous voltage (it was out of the main component, and has just been reconnected) starts from
     * the voltage of the nearest bus which has one: starting from a uniform value next to buses which keep their
     * previous angle is a huge mismatch for the solver.
     */
    private static Optional<LfBus> findNearestBusWithVoltage(LfBus bus) {
        Set<LfBus> visited = new HashSet<>();
        Deque<LfBus> queue = new ArrayDeque<>();
        visited.add(bus);
        queue.add(bus);
        while (!queue.isEmpty()) {
            LfBus current = queue.poll();
            for (LfBranch branch : current.getBranches()) {
                if (branch.isDisabled() || branch.getBus1() == null || branch.getBus2() == null) {
                    continue;
                }
                LfBus other = branch.getBus1() == current ? branch.getBus2() : branch.getBus1();
                if (other.isDisabled() || !visited.add(other)) {
                    continue;
                }
                if (!Double.isNaN(other.getV()) && !Double.isNaN(other.getAngle())) {
                    return Optional.of(other);
                }
                queue.add(other);
            }
        }
        return Optional.empty();
    }

    @Override
    public double getMagnitude(LfBus bus) {
        double v = bus.getV();
        if (Double.isNaN(v)) {
            if (defaultToUniformValue) {
                return findNearestBusWithVoltage(bus).map(LfBus::getV).orElseGet(() -> defaultVoltageInitializer.getMagnitude(bus));
            } else {
                throw new PowsyblException("Voltage magnitude is undefined for bus '" + bus.getId() + "'");
            }
        }
        return v;
    }

    @Override
    public double getAngle(LfBus bus) {
        double angle = bus.getAngle();
        if (Double.isNaN(angle)) {
            if (defaultToUniformValue) {
                return findNearestBusWithVoltage(bus).map(LfBus::getAngle).orElseGet(() -> defaultVoltageInitializer.getAngle(bus));
            } else {
                throw new PowsyblException("Voltage angle is undefined for bus '" + bus.getId() + "'");
            }
        }
        return angle;
    }

    @Override
    public double getDcVoltage(LfDcBus dcBus) {
        double v = dcBus.getV();
        if (Double.isNaN(v)) {
            if (defaultToUniformValue) {
                return defaultVoltageInitializer.getDcVoltage(dcBus);
            } else {
                throw new PowsyblException("Voltage is undefined for dcBus '" + dcBus.getId() + "'");
            }
        }
        return v;
    }
}
