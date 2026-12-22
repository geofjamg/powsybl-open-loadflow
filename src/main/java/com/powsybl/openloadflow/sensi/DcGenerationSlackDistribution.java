/**
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.sensi;

import com.powsybl.loadflow.LoadFlowParameters;
import com.powsybl.openloadflow.dc.DcLoadFlowContext;
import com.powsybl.openloadflow.dc.DcLoadFlowParameters;
import com.powsybl.openloadflow.dc.equations.DcEquationType;
import com.powsybl.openloadflow.equations.Equation;
import com.powsybl.openloadflow.network.LfBus;
import com.powsybl.openloadflow.network.LfGenerator;
import com.powsybl.openloadflow.network.LfNetwork;
import com.powsybl.openloadflow.network.util.ActivePowerDistribution;
import com.powsybl.openloadflow.network.util.GenerationActivePowerDistributionStep;
import com.powsybl.openloadflow.network.util.GenerationActivePowerDistributionStep.ParticipationType;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A picture of the injections of a LF network, to compute the DC target vector of the states which lose buses without
 * modifying the LF network, when the slack is distributed on generators (or not distributed at all).
 * <p>
 * The distribution of the slack on the generators is the one of {@link ActivePowerDistribution} with a
 * {@link GenerationActivePowerDistributionStep}: the generators go back to their initial target, then the mismatch of
 * the remaining buses is distributed on the participating generators, iteratively as some of them reach a limit. It is
 * computed here on arrays: any change of {@link GenerationActivePowerDistributionStep} has to be reported here (the
 * tests compare both).
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
final class DcGenerationSlackDistribution {

    // target vector of the LF network, as it is when the picture is taken (no slack distribution)
    private final double[] targetVectorTemplate;

    // by bus num: column of the active target P equation in the target vector (-1 if none)
    private final int[] busColumns;

    // by bus num: generation minus load, as in the active power mismatch of the network
    private final double[] busMismatches;

    // by bus num: true if the generators of the bus may participate (disabled buses aside)
    private final boolean[] busParticipating;

    // null if the slack is not distributed
    private final ParticipationType participationType;

    private final boolean useActiveLimits;

    // generators which are participating, and the reference generator: in the order of the buses, then of the generators of a bus
    private final LfBus[] generatorBuses;
    private final boolean[] generatorParticipating;
    private final double[] generatorTargetP;
    private final double[] generatorInitialTargetP;
    private final double[] generatorMinTargetP;
    private final double[] generatorMaxTargetP;
    private final double[] generatorMinP;
    private final double[] generatorMaxP;
    private final double[] generatorDroop;
    private final double[] generatorParticipationFactor;

    // index of the reference generator, -1 if none
    private final int referenceGeneratorIndex;

    private DcGenerationSlackDistribution(double[] targetVectorTemplate, int[] busColumns, double[] busMismatches, boolean[] busParticipating,
                                          ParticipationType participationType, boolean useActiveLimits, List<LfGenerator> generators,
                                          LfGenerator referenceGenerator) {
        this.targetVectorTemplate = targetVectorTemplate;
        this.busColumns = busColumns;
        this.busMismatches = busMismatches;
        this.busParticipating = busParticipating;
        this.participationType = participationType;
        this.useActiveLimits = useActiveLimits;
        int generatorCount = generators.size();
        generatorBuses = new LfBus[generatorCount];
        generatorParticipating = new boolean[generatorCount];
        generatorTargetP = new double[generatorCount];
        generatorInitialTargetP = new double[generatorCount];
        generatorMinTargetP = new double[generatorCount];
        generatorMaxTargetP = new double[generatorCount];
        generatorMinP = new double[generatorCount];
        generatorMaxP = new double[generatorCount];
        generatorDroop = new double[generatorCount];
        generatorParticipationFactor = new double[generatorCount];
        int referenceIndex = -1;
        for (int i = 0; i < generatorCount; i++) {
            LfGenerator generator = generators.get(i);
            generatorBuses[i] = generator.getBus();
            generatorParticipating[i] = generator.isParticipating();
            generatorTargetP[i] = generator.getTargetP();
            generatorInitialTargetP[i] = generator.getInitialTargetP();
            generatorMinTargetP[i] = generator.getMinTargetP();
            generatorMaxTargetP[i] = generator.getMaxTargetP();
            generatorMinP[i] = generator.getMinP();
            generatorMaxP[i] = generator.getMaxP();
            generatorDroop[i] = generator.getDroop();
            generatorParticipationFactor[i] = generator.getParticipationFactor();
            if (generator == referenceGenerator) {
                referenceIndex = i;
            }
        }
        referenceGeneratorIndex = referenceIndex;
    }

    private static ParticipationType getParticipationType(LoadFlowParameters.BalanceType balanceType) {
        return switch (balanceType) {
            case PROPORTIONAL_TO_GENERATION_P_MAX -> ParticipationType.MAX;
            case PROPORTIONAL_TO_GENERATION_P -> ParticipationType.TARGET;
            case PROPORTIONAL_TO_GENERATION_PARTICIPATION_FACTOR -> ParticipationType.PARTICIPATION_FACTOR;
            case PROPORTIONAL_TO_GENERATION_REMAINING_MARGIN -> ParticipationType.REMAINING_MARGIN;
            case PROPORTIONAL_TO_LOAD, PROPORTIONAL_TO_CONFORM_LOAD -> null;
        };
    }

    /**
     * Takes the picture of the LF network as it is: the injection actions to take into account have to be applied on it.
     *
     * @param base the picture of the same LF network taken before these injection actions, null if there is none: the
     *             target vector of the new picture is then deduced from the one of the base picture, instead of being
     *             computed again from the LF network
     * @return null if the target vector of this network cannot be computed from a picture (slack distributed on loads,
     * several slack buses)
     */
    static DcGenerationSlackDistribution create(DcLoadFlowContext loadFlowContext, DcGenerationSlackDistribution base) {
        DcLoadFlowParameters parameters = loadFlowContext.getParameters();
        ParticipationType participationType = null;
        if (parameters.isDistributedSlack()) {
            participationType = getParticipationType(parameters.getBalanceType());
            if (participationType == null) {
                return null;
            }
        }
        LfNetwork lfNetwork = loadFlowContext.getNetwork();
        LfGenerator referenceGenerator = lfNetwork.getSynchronousNetworks().getFirst().getReferenceGenerator();
        int busCount = lfNetwork.getBuses().size();
        int[] busColumns = base != null ? base.busColumns : new int[busCount];
        double[] targetVectorTemplate = base != null ? base.targetVectorTemplate.clone() : null;
        double[] busMismatches = new double[busCount];
        boolean[] busParticipating = new boolean[busCount];
        List<LfGenerator> generators = new ArrayList<>();
        boolean referenceGeneratorFound = referenceGenerator == null;
        for (LfBus bus : lfNetwork.getBuses()) {
            busMismatches[bus.getNum()] = bus.getGenerationTargetP() - bus.getLoadTargetP();
            if (base == null) {
                int column = loadFlowContext.getEquationSystem().getEquation(bus.getNum(), DcEquationType.BUS_TARGET_P)
                        .filter(Equation::isActive)
                        .map(Equation::getColumn)
                        .orElse(-1);
                if (column >= 0 && bus.isSlack()) {
                    // several slack buses: the target of a slack bus depends on the mismatch
                    return null;
                }
                busColumns[bus.getNum()] = column;
            } else if (busColumns[bus.getNum()] >= 0 && busMismatches[bus.getNum()] != base.busMismatches[bus.getNum()]) {
                // the target of a bus is its mismatch (see DcTargetVector)
                targetVectorTemplate[busColumns[bus.getNum()]] += busMismatches[bus.getNum()] - base.busMismatches[bus.getNum()];
            }
            busParticipating[bus.getNum()] = bus.isParticipating() && !bus.isFictitious();
            for (LfGenerator generator : bus.getGenerators()) {
                if (generator.isParticipating() || generator == referenceGenerator) {
                    generators.add(generator);
                    referenceGeneratorFound |= generator == referenceGenerator;
                }
            }
        }
        if (!referenceGeneratorFound) {
            return null;
        }
        if (targetVectorTemplate == null) {
            targetVectorTemplate = loadFlowContext.getTargetVector().getArray().clone();
        }
        return new DcGenerationSlackDistribution(targetVectorTemplate, busColumns, busMismatches, busParticipating, participationType,
                parameters.getNetworkParameters().isUseActiveLimits(), generators, referenceGenerator);
    }

    private boolean isRemaining(LfBus bus, Set<LfBus> lostBuses) {
        return !bus.isDisabled() && !lostBuses.contains(bus);
    }

    private double getParticipationFactor(int i, double targetP, double mismatch) {
        return switch (participationType) {
            case MAX -> generatorMaxP[i] / generatorDroop[i];
            case TARGET -> Math.abs(targetP);
            case PARTICIPATION_FACTOR -> generatorParticipationFactor[i];
            case REMAINING_MARGIN -> {
                double minP = generatorMinP[i];
                double maxP = generatorMaxP[i];
                if (targetP < 0) {
                    maxP = Math.min(maxP, 0);
                } else {
                    minP = Math.max(minP, 0);
                }
                yield mismatch > 0. ? Math.max(0.0, maxP - targetP) : Math.max(0.0, targetP - minP);
            }
        };
    }

    private boolean isParticipating(int i) {
        if (!generatorParticipating[i]) {
            return false;
        }
        return switch (participationType) {
            case MAX -> generatorDroop[i] != 0;
            case PARTICIPATION_FACTOR -> generatorParticipationFactor[i] > 0;
            case TARGET, REMAINING_MARGIN -> true;
        };
    }

    /**
     * The target P of the generators once the slack is distributed, the given buses being lost.
     */
    private double[] distribute(LfNetwork lfNetwork, Set<LfBus> lostBuses) {
        double mismatch = 0;
        for (LfBus bus : lfNetwork.getBuses()) {
            if (isRemaining(bus, lostBuses)) {
                mismatch += busMismatches[bus.getNum()];
            }
        }
        mismatch = -mismatch;

        int generatorCount = generatorBuses.length;
        double[] targetP = generatorTargetP.clone();
        boolean[] onParticipatingBus = new boolean[generatorCount];
        for (int i = 0; i < generatorCount; i++) {
            LfBus bus = generatorBuses[i];
            onParticipatingBus[i] = busParticipating[bus.getNum()] && isRemaining(bus, lostBuses);
        }

        // the generators go back to their initial target
        double referencePreviousMismatch = 0;
        if (referenceGeneratorIndex >= 0) {
            referencePreviousMismatch -= generatorInitialTargetP[referenceGeneratorIndex] - targetP[referenceGeneratorIndex];
            targetP[referenceGeneratorIndex] = generatorInitialTargetP[referenceGeneratorIndex];
        }
        double previousMismatch = 0;
        for (int i = 0; i < generatorCount; i++) {
            if (onParticipatingBus[i] && generatorParticipating[i]) {
                previousMismatch -= generatorInitialTargetP[i] - targetP[i];
                targetP[i] = generatorInitialTargetP[i];
            }
        }
        double remainingMismatch = mismatch + (previousMismatch + referencePreviousMismatch);

        // participating generators
        int[] elements = new int[generatorCount];
        double[] factors = new double[generatorCount];
        int elementCount = 0;
        for (int i = 0; i < generatorCount; i++) {
            if (onParticipatingBus[i]) {
                double factor = getParticipationFactor(i, targetP[i], remainingMismatch);
                if (isParticipating(i) && factor != 0) {
                    elements[elementCount] = i;
                    factors[elementCount] = factor;
                    elementCount++;
                }
            }
        }

        while (elementCount > 0 && Math.abs(remainingMismatch) > ActivePowerDistribution.P_RESIDUE_EPS) {
            double factorSum = 0;
            for (int e = 0; e < elementCount; e++) {
                factorSum += factors[e];
            }
            if (factorSum <= 0.0) {
                break;
            }
            // the factors are normalized at each iteration, as some generators may have reached a limit
            double done = 0;
            int newElementCount = 0;
            for (int e = 0; e < elementCount; e++) {
                int i = elements[e];
                double factor = factors[e] / factorSum;
                double minTargetP = useActiveLimits ? generatorMinTargetP[i] : -Double.MAX_VALUE;
                double maxTargetP = useActiveLimits ? generatorMaxTargetP[i] : Double.MAX_VALUE;
                double oldTargetP = targetP[i];
                // the sign of the generation does not change
                if (oldTargetP < 0) {
                    maxTargetP = Math.min(maxTargetP, 0);
                } else {
                    minTargetP = Math.max(minTargetP, 0);
                }
                double newTargetP = oldTargetP + remainingMismatch * factor;
                boolean atLimit = false;
                if (remainingMismatch > 0 && newTargetP > maxTargetP) {
                    newTargetP = maxTargetP;
                    atLimit = true;
                } else if (remainingMismatch < 0 && newTargetP < minTargetP) {
                    newTargetP = minTargetP;
                    atLimit = true;
                }
                if (newTargetP != oldTargetP) {
                    targetP[i] = newTargetP;
                    done += newTargetP - oldTargetP;
                }
                if (!atLimit) {
                    elements[newElementCount] = i;
                    factors[newElementCount] = factor;
                    newElementCount++;
                }
            }
            elementCount = newElementCount;
            remainingMismatch -= done;
        }
        return targetP;
    }

    /**
     * The target vector once the given buses are lost: their injections are removed, and the slack is distributed on
     * the generators of the remaining buses.
     */
    double[] computeTargetVector(LfNetwork lfNetwork, Set<LfBus> lostBuses) {
        double[] targetVector = targetVectorTemplate.clone();
        if (participationType != null) {
            double[] targetP = distribute(lfNetwork, lostBuses);
            for (int i = 0; i < targetP.length; i++) {
                int column = busColumns[generatorBuses[i].getNum()];
                if (column >= 0 && targetP[i] != generatorTargetP[i]) {
                    targetVector[column] += targetP[i] - generatorTargetP[i];
                }
            }
        }
        for (LfBus bus : lostBuses) {
            int column = busColumns[bus.getNum()];
            if (column >= 0) {
                targetVector[column] = 0;
            }
        }
        return targetVector;
    }
}
