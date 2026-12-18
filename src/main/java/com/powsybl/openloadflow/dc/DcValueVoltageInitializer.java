/**
 * Copyright (c) 2019, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.dc;

import com.powsybl.commons.PowsyblException;
import com.powsybl.commons.report.ReportNode;
import com.powsybl.loadflow.LoadFlowParameters;
import com.powsybl.math.matrix.MatrixFactory;
import com.powsybl.openloadflow.OpenLoadFlowParameters;
import com.powsybl.openloadflow.dc.equations.DcApproximationType;
import com.powsybl.openloadflow.dc.equations.DcEquationSystemCreationParameters;
import com.powsybl.openloadflow.network.*;
import com.powsybl.openloadflow.network.util.VoltageInitializer;
import com.powsybl.openloadflow.util.Reports;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
public class DcValueVoltageInitializer implements VoltageInitializer {

    public static final String NAME = "DC Values";

    private final LfNetworkParameters networkParameters;

    private final boolean distributedSlack;

    private final LoadFlowParameters.BalanceType balanceType;

    private final boolean useTransformerRatio;

    private final DcApproximationType dcApproximationType;

    private final MatrixFactory matrixFactory;

    private final int maxOuterLoopIterations;

    public DcValueVoltageInitializer(LfNetworkParameters networkParameters, boolean distributedSlack, LoadFlowParameters.BalanceType balanceType,
                                     boolean useTransformerRatio, DcApproximationType dcApproximationType, MatrixFactory matrixFactory, int maxOuterLoopIterations) {
        this.networkParameters = Objects.requireNonNull(networkParameters);
        this.distributedSlack = distributedSlack;
        this.balanceType = Objects.requireNonNull(balanceType);
        this.useTransformerRatio = useTransformerRatio;
        this.dcApproximationType = Objects.requireNonNull(dcApproximationType);
        this.matrixFactory = Objects.requireNonNull(matrixFactory);
        this.maxOuterLoopIterations = maxOuterLoopIterations;
    }

    private static <T> void addRestorer(List<Runnable> restorers, T value, Consumer<T> setter) {
        if (value != null) {
            restorers.add(() -> setter.accept(value));
        }
    }

    private static List<Runnable> saveEvaluables(LfNetwork network) {
        List<Runnable> restorers = new ArrayList<>();
        for (LfBus bus : network.getBuses()) {
            addRestorer(restorers, bus.getP(), bus::setP);
        }
        for (LfBranch branch : network.getBranches()) {
            addRestorer(restorers, branch.getA1(), branch::setA1);
            addRestorer(restorers, branch.getP1(), branch::setP1);
            addRestorer(restorers, branch.getClosedP1(), branch::setClosedP1);
            addRestorer(restorers, branch.getP2(), branch::setP2);
            addRestorer(restorers, branch.getClosedP2(), branch::setClosedP2);
            addRestorer(restorers, branch.getI1(), branch::setI1);
            addRestorer(restorers, branch.getI2(), branch::setI2);
        }
        for (LfHvdc hvdc : network.getHvdcs()) {
            addRestorer(restorers, hvdc.getP1(), hvdc::setP1);
            addRestorer(restorers, hvdc.getP2(), hvdc::setP2);
        }
        return restorers;
    }

    @Override
    public void prepare(LfNetwork network, ReportNode reportNode) {
        ReportNode originalReportNode = network.getReportNode();
        network.setReportNode(Reports.reportVoltageInitializer(reportNode, NAME));

        if (!network.getDcBuses().isEmpty()) {
            // Throw exception here, otherwise DC load flow will run anyway
            throw new PowsyblException("DC initialization is not yet supported with AcDcNetwork");
        }

        // in case of distributed slack, we need to save and restore generators and loads target p which might have been
        // modified by slack distribution, so that AC load flow can restart from original state
        List<BusDcState> busStates = distributedSlack ? ElementState.save(network.getBuses(), BusDcState::save) : null;

        LfNetworkParameters networkParametersDcInit = new LfNetworkParameters(networkParameters)
                .setPhaseControl(false); // not supported yet.

        DcEquationSystemCreationParameters creationParameters = new DcEquationSystemCreationParameters()
                .setUpdateFlows(false)
                .setForcePhaseControlOffAndAddAngle1Var(false)
                .setUseTransformerRatio(useTransformerRatio)
                .setDcApproximationType(dcApproximationType);
        DcLoadFlowParameters parameters = new DcLoadFlowParameters()
                .setNetworkParameters(networkParametersDcInit)
                .setEquationSystemCreationParameters(creationParameters)
                .setMatrixFactory(matrixFactory)
                .setDistributedSlack(distributedSlack)
                .setBalanceType(balanceType)
                .setSetVToNan(false)
                .setSlackDistributionFailureBehavior(OpenLoadFlowParameters.SlackDistributionFailureBehavior.LEAVE_ON_SLACK_BUS)
                .setMaxOuterLoopIterations(maxOuterLoopIterations);

        // the DC equation system created here sets its own equations and terms on the buses, the branches and the HVDC
        // lines: when an AC equation system already exists on this network (a load flow run again on the same
        // context, in a sensitivity analysis for instance), its ones are set back, otherwise the AC calculation would
        // read the active power of the slack bus and the flows of the branches in this DC equation system
        List<Runnable> evaluableRestorers = saveEvaluables(network);
        // the DC equation system also registers a listener on the network, which nothing removes: it would keep this
        // equation system alive, and updated, as long as the network is (one more for each initialization when the
        // load flow is run again and again on the same network, in a sensitivity analysis for instance)
        Set<LfNetworkListener> listenersBefore = Collections.newSetFromMap(new IdentityHashMap<>());
        listenersBefore.addAll(network.getListeners());
        try (DcLoadFlowContext context = new DcLoadFlowContext(network, parameters)) {
            DcLoadFlowEngine engine = new DcLoadFlowEngine(context);
            if (!engine.run().isSuccess()) {
                throw new PowsyblException("DC loadflow failed, impossible to initialize voltage angle from DC values");
            }
        } finally {
            evaluableRestorers.forEach(Runnable::run);
            // the listeners which were not there before are the ones registered by this DC calculation
            List.copyOf(network.getListeners()).stream()
                    .filter(listener -> !listenersBefore.contains(listener))
                    .forEach(network::removeListener);
        }

        if (busStates != null) {
            ElementState.restore(busStates);
        }
        network.setReportNode(originalReportNode);
    }

    @Override
    public double getMagnitude(LfBus bus) {
        return 1;
    }

    @Override
    public double getAngle(LfBus bus) {
        return bus.getAngle();
    }

    @Override
    public double getDcVoltage(LfDcBus dcBus) {
        throw new PowsyblException("DC initialization is not yet supported with AcDcNetwork");
    }
}
