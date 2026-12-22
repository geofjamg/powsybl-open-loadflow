/*
 * Copyright (c) 2020-2025, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.sensi;

import com.powsybl.commons.report.ReportNode;
import com.powsybl.loadflow.LoadFlowParameters;
import com.powsybl.math.matrix.DenseMatrix;
import com.powsybl.openloadflow.dc.DcLoadFlowContext;
import com.powsybl.openloadflow.dc.DcLoadFlowParameters;
import com.powsybl.openloadflow.dc.equations.DcEquationType;
import com.powsybl.openloadflow.dc.equations.DcVariableType;
import com.powsybl.openloadflow.dc.fastdc.WoodburyEngine;
import com.powsybl.openloadflow.equations.Equation;
import com.powsybl.openloadflow.network.*;
import com.powsybl.openloadflow.network.action.*;
import com.powsybl.openloadflow.network.util.ActivePowerDistribution;
import com.powsybl.openloadflow.network.util.ParticipatingElement;
import java.util.*;
import java.util.stream.Stream;

/**
 * Computes the flow states of the states of a DC sensitivity analysis (base case, contingencies, operator strategies)
 * for one LF network, sharing between them what they have in common: target vectors, solutions of the DC system for
 * these vectors and for unit targets, pictures of the injections.
 * <p>
 * What is shared is only valid for the LF network and the equation system of the load flow context given at creation,
 * the LF network being in its base state each time {@link #calculate} is called (what a calculation changes on it is
 * restored). Nothing is ever reset: an instance is created for each analysis of a LF network.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
final class DcFlowStatesCalculator {

    /**
     * To compare, in tests, with the flow states computed by a load flow for each state.
     */
    static boolean flowStatesSuperposition = true;

    /**
     * To compare, in tests, with the slack distributed on the generators of the LF network for each state.
     */
    static boolean generationSlackDistributionOnArrays = true;

    /**
     * The flow states which only depend on the disabled buses and on the lost HVDC lines, when the injections are the
     * ones of the base network: the slack distribution and the target vector are the same for all the contingencies
     * and operator strategies which share them, whatever their disabled branches and their phase shifts.
     *
     */
    private static final class ReferenceFlowStates {

        // the target vector, with the phase shifts of the network
        private final double[] targetVector;

        // the solution of the DC system for this target vector
        private final double[] states;

        // the solution of the DC system for the distribution of 1 per unit of slack, computed when needed
        private double[] slackDistributionStates;

        private ReferenceFlowStates(double[] targetVector, double[] states) {
            this.targetVector = targetVector;
            this.states = states;
        }
    }

    private record ReferenceFlowStatesKey(Set<LfBus> disabledBuses, Set<LfHvdc> lostHvdcs) {
    }

    // the injection actions (generator, load, HVDC) are identified by their id, in the order they are applied
    private record InjectionActionsFlowStatesKey(Set<LfBus> disabledBuses, Set<LfHvdc> lostHvdcs, List<String> injectionActionIds) {
    }

    private static final int REFERENCE_FLOW_STATES_CACHE_SIZE = 128;

    private final DcLoadFlowContext loadFlowContext;

    private final Map<ReferenceFlowStatesKey, ReferenceFlowStates> referenceFlowStatesCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ReferenceFlowStatesKey, ReferenceFlowStates> eldest) {
            return size() > REFERENCE_FLOW_STATES_CACHE_SIZE;
        }
    };

    private final Map<InjectionActionsFlowStatesKey, ReferenceFlowStates> injectionActionsFlowStatesCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<InjectionActionsFlowStatesKey, ReferenceFlowStates> eldest) {
            return size() > REFERENCE_FLOW_STATES_CACHE_SIZE;
        }
    };

    // by ids of the injection actions
    private final Map<List<String>, Optional<DcGenerationSlackDistribution>> generationSlackDistributions = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<List<String>, Optional<DcGenerationSlackDistribution>> eldest) {
            return size() > 16;
        }
    };

    // states for a target of 1 (radian for a phase shift, per unit for an injection), by column of the target vector
    private final Map<Integer, double[]> unitTargetStates = new HashMap<>();

    /**
     * The injections of the base network, before any slack distribution: with them, the target vector of the states which
     * lose buses is computed without modifying the LF network, when the slack is distributed on loads.
     *
     * @param targetVectorTemplate a target vector of the base network, for the values which are not bus injections
     * @param busTargets           target P of the buses, by bus num
     * @param busParticipations    participation of the loads of the buses to the slack distribution, weighted as in the
     *                             target P of the bus, by bus num
     * @param busColumns           column of the target P equation of the buses in the target vector, by bus num (-1 if
     *                             it has none or if it is not active)
     */
    private record BaseInjections(double[] targetVectorTemplate, double[] busTargets, double[] busParticipations, int[] busColumns) {

        static BaseInjections create(DcLoadFlowContext loadFlowContext, double[] targetVectorTemplate) {
            LfNetwork lfNetwork = loadFlowContext.getNetwork();
            int busCount = lfNetwork.getBuses().size();
            double[] busTargets = new double[busCount];
            double[] busParticipations = new double[busCount];
            int[] busColumns = new int[busCount];
            for (LfBus bus : lfNetwork.getBuses()) {
                busTargets[bus.getNum()] = bus.getTargetP();
                busColumns[bus.getNum()] = loadFlowContext.getEquationSystem().getEquation(bus.getNum(), DcEquationType.BUS_TARGET_P)
                        .filter(Equation::isActive)
                        .map(Equation::getColumn)
                        .orElse(-1);
            }
            // all the buses, the ones which are isolated in the base network too: an action may reconnect them
            for (LfBus bus : ActivePowerDistribution.filterParticipatingBuses(lfNetwork.getBuses())) {
                for (LfLoad load : bus.getLoads()) {
                    busParticipations[bus.getNum()] += load.getAbsVariableTargetP()
                            * load.getLoadModel().flatMap(loadModel -> loadModel.getExpTermP(0).map(LfLoadModel.ExpTerm::c)).orElse(1d);
                }
            }
            return new BaseInjections(targetVectorTemplate, busTargets, busParticipations, busColumns);
        }

        /**
         * The target vector once the given buses are lost: their injections are removed, and the mismatch of the remaining
         * ones is distributed on the remaining participating loads. Null if no load participates any more.
         */
        double[] computeTargetVector(LfNetwork lfNetwork, Set<LfBus> disabledBuses) {
            double mismatch = 0;
            double participationSum = 0;
            for (LfBus bus : lfNetwork.getBuses()) {
                if (!bus.isDisabled() && !disabledBuses.contains(bus)) {
                    mismatch -= busTargets[bus.getNum()];
                    participationSum += busParticipations[bus.getNum()];
                }
            }
            boolean distributed = Math.abs(mismatch) > ActivePowerDistribution.P_RESIDUE_EPS;
            if (distributed && participationSum == 0) {
                return null;
            }
            double[] targetVector = targetVectorTemplate.clone();
            for (LfBus bus : lfNetwork.getBuses()) {
                int column = busColumns[bus.getNum()];
                if (column >= 0) {
                    targetVector[column] = bus.isDisabled() || disabledBuses.contains(bus) ? 0
                            : busTargets[bus.getNum()] + (distributed ? mismatch * busParticipations[bus.getNum()] / participationSum : 0);
                }
            }
            return targetVector;
        }
    }

    // injections of the base network of the LF network which is analysed, if the slack is distributed on loads
    private BaseInjections baseInjectionsData;

    private boolean baseInjectionsDataToCreate = true;

    DcFlowStatesCalculator(DcLoadFlowContext loadFlowContext) {
        this.loadFlowContext = Objects.requireNonNull(loadFlowContext);
    }

    /**
     * Calculate the active power flows for pre-contingency or a post-contingency state.
     * The interesting disabled branches are only phase shifters.
     *
     * @param baseInjections true if the injections of the LF network are the ones of the base network, false if a
     *                       contingency has been applied on them
     */
    DenseMatrix calculate(List<ParticipatingElement> participatingElements, DisabledNetwork disabledNetwork, List<LfAction> actions,
                          ReportNode reportNode, boolean baseInjections) {
        if (flowStatesSuperposition && baseInjections && !isSlackDistributionLinear(loadFlowContext.getParameters(), actions)) {
            return calculateFlowStatesWithInjectionActions(participatingElements, disabledNetwork, actions, reportNode);
        }
        if (!flowStatesSuperposition || !baseInjections) {
            double[] targetVector = computeTargetVector(loadFlowContext, participatingElements, disabledNetwork, actions);
            WoodburyEngine.getPhaseShiftTargets(loadFlowContext, disabledNetwork, actions).forEach((column, a1) -> targetVector[column] = a1);
            WoodburyEngine.solveDc(targetVector, loadFlowContext, reportNode);
            return new DenseMatrix(targetVector.length, 1, targetVector);
        }

        // the load flow is linear, the phase shifts do not change the balance, and the slack is distributed on the loads
        // in proportion to the generation changes: the states are the reference ones, plus the states of each phase
        // shift change and of each generation change
        ReferenceFlowStatesKey key = new ReferenceFlowStatesKey(disabledNetwork.getBuses(), disabledNetwork.getHvdcs());
        ReferenceFlowStates reference = referenceFlowStatesCache.get(key);
        if (reference == null) {
            // when the slack is distributed on loads, the target vector is computed from the injections of the base
            // network, without modifying the LF network: the mismatch of the remaining buses is distributed on their loads
            double[] targetVector = baseInjectionsData != null && disabledNetwork.getHvdcs().isEmpty()
                    ? baseInjectionsData.computeTargetVector(loadFlowContext.getNetwork(), disabledNetwork.getBuses())
                    : null;
            // when it is distributed on generators (or not distributed), from a picture of the injections of the base network
            DcGenerationSlackDistribution slackDistribution = targetVector == null
                    ? getGenerationSlackDistribution(participatingElements, Collections.emptyList(), Collections.emptyList())
                    : null;
            if (slackDistribution != null) {
                targetVector = slackDistribution.computeTargetVector(loadFlowContext.getNetwork(), disabledNetwork.getBuses());
                WoodburyEngine.removeLostHvdcInjections(loadFlowContext, disabledNetwork, targetVector);
            }
            if (targetVector == null) {
                DisabledNetwork disabledNetworkWithoutBranches = new DisabledNetwork(disabledNetwork.getBuses(), Collections.emptySet(), disabledNetwork.getHvdcs());
                targetVector = computeTargetVector(loadFlowContext, participatingElements, disabledNetworkWithoutBranches, Collections.emptyList());
                if (baseInjectionsDataToCreate) {
                    // first reference of the analysis: the LF network is the base one, and the participating elements too
                    baseInjectionsDataToCreate = false;
                    DcLoadFlowParameters parameters = loadFlowContext.getParameters();
                    if (parameters.isDistributedSlack() && parameters.getBalanceType() == LoadFlowParameters.BalanceType.PROPORTIONAL_TO_LOAD
                            && loadFlowContext.getNetwork().getSynchronousNetworks().getFirst().getSlackBuses().size() == 1) {
                        baseInjectionsData = BaseInjections.create(loadFlowContext, targetVector);
                    }
                }
            }
            double[] states = targetVector.clone();
            WoodburyEngine.solveDc(states, loadFlowContext, reportNode);
            reference = new ReferenceFlowStates(targetVector, states);
            referenceFlowStatesCache.put(new ReferenceFlowStatesKey(Set.copyOf(disabledNetwork.getBuses()), Set.copyOf(disabledNetwork.getHvdcs())), reference);
        }
        double[] dx = reference.states.clone();
        for (Map.Entry<Integer, Double> phaseShiftTarget : WoodburyEngine.getPhaseShiftTargets(loadFlowContext, disabledNetwork, actions).entrySet()) {
            int column = phaseShiftTarget.getKey();
            addStates(dx, phaseShiftTarget.getValue() - reference.targetVector[column], getUnitTargetStates(column, reportNode));
        }
        double generationChange = 0;
        for (Map.Entry<LfGenerator, Double> e : getGenerationChanges(actions).entrySet()) {
            LfBus bus = e.getKey().getBus();
            if (bus.isDisabled() || disabledNetwork.getBuses().contains(bus)) {
                continue;
            }
            generationChange += e.getValue();
            Optional<Equation<DcVariableType, DcEquationType>> equation = loadFlowContext.getEquationSystem().getEquation(bus.getNum(), DcEquationType.BUS_TARGET_P)
                    .filter(Equation::isActive);
            if (equation.isPresent()) {
                addStates(dx, e.getValue(), getUnitTargetStates(equation.get().getColumn(), reportNode));
            }
        }
        if (generationChange != 0 && loadFlowContext.getParameters().isDistributedSlack()) {
            if (reference.slackDistributionStates == null) {
                reference.slackDistributionStates = computeSlackDistributionStates(loadFlowContext, participatingElements, disabledNetwork, reportNode);
            }
            // the loads increase as much as the generation
            addStates(dx, -generationChange, reference.slackDistributionStates);
        }
        return new DenseMatrix(dx.length, 1, dx);
    }

    /**
     * Flow states when the target vector is not linear with the injection changes of the actions (see
     * {@link #isSlackDistributionLinear}): the target vector has to be computed with the actions applied on the LF
     * network. But it only depends on these actions, on the lost buses and on the lost HVDC lines: the states which
     * share them (the same preventive redispatching simulated after each contingency, for instance) share the target
     * vector and the solution of the DC system, which are computed once. What differs from one state to another, the
     * phase shifts of the lost or moved phase tap changers, does not change the balance: it is superposed.
     */
    private DenseMatrix calculateFlowStatesWithInjectionActions(List<ParticipatingElement> participatingElements,
                                                                DisabledNetwork disabledNetwork, List<LfAction> actions, ReportNode reportNode) {
        List<LfAction> injectionActions = new ArrayList<>();
        List<String> injectionActionIds = new ArrayList<>();
        for (LfAction action : actions) {
            if (action instanceof LfGeneratorAction || action instanceof LfLoadAction || action instanceof LfHvdcAction) {
                injectionActions.add(action);
                injectionActionIds.add(action.getId());
            }
        }
        InjectionActionsFlowStatesKey key = new InjectionActionsFlowStatesKey(Set.copyOf(disabledNetwork.getBuses()), Set.copyOf(disabledNetwork.getHvdcs()), injectionActionIds);
        ReferenceFlowStates reference = injectionActionsFlowStatesCache.get(key);
        if (reference == null) {
            DisabledNetwork disabledNetworkWithoutBranches = new DisabledNetwork(disabledNetwork.getBuses(), Collections.emptySet(), disabledNetwork.getHvdcs());
            DcGenerationSlackDistribution slackDistribution = getGenerationSlackDistribution(participatingElements, injectionActions, injectionActionIds);
            double[] targetVector;
            if (slackDistribution != null) {
                targetVector = slackDistribution.computeTargetVector(loadFlowContext.getNetwork(), disabledNetwork.getBuses());
                WoodburyEngine.removeLostHvdcInjections(loadFlowContext, disabledNetworkWithoutBranches, targetVector);
            } else {
                targetVector = computeTargetVector(loadFlowContext, participatingElements, disabledNetworkWithoutBranches, injectionActions);
            }
            double[] states = targetVector.clone();
            WoodburyEngine.solveDc(states, loadFlowContext, reportNode);
            reference = new ReferenceFlowStates(targetVector, states);
            injectionActionsFlowStatesCache.put(key, reference);
        }
        double[] dx = reference.states.clone();
        for (Map.Entry<Integer, Double> phaseShiftTarget : WoodburyEngine.getPhaseShiftTargets(loadFlowContext, disabledNetwork, actions).entrySet()) {
            int column = phaseShiftTarget.getKey();
            addStates(dx, phaseShiftTarget.getValue() - reference.targetVector[column], getUnitTargetStates(column, reportNode));
        }
        return new DenseMatrix(dx.length, 1, dx);
    }

    /**
     * The picture of the injections of the LF network once the given injection actions are applied, to compute the target
     * vector of the states which lose buses without modifying the LF network. Null if it cannot be used for this network.
     */
    private DcGenerationSlackDistribution getGenerationSlackDistribution(List<ParticipatingElement> participatingElements,
                                                                         List<LfAction> injectionActions, List<String> injectionActionIds) {
        if (!generationSlackDistributionOnArrays) {
            return null;
        }
        Optional<DcGenerationSlackDistribution> slackDistribution = generationSlackDistributions.get(injectionActionIds);
        if (slackDistribution == null && injectionActions.isEmpty()) {
            slackDistribution = Optional.ofNullable(DcGenerationSlackDistribution.create(loadFlowContext, null));
            generationSlackDistributions.put(List.of(), slackDistribution);
        } else if (slackDistribution == null) {
            // from the picture without injection action, which is taken first
            DcGenerationSlackDistribution base = getGenerationSlackDistribution(participatingElements, Collections.emptyList(), Collections.emptyList());
            if (base != null) {
                List<BusState> busStates = saveBusStates(loadFlowContext, participatingElements, injectionActions);
                WoodburyEngine.applyInjectionActions(loadFlowContext, injectionActions);
                slackDistribution = Optional.ofNullable(DcGenerationSlackDistribution.create(loadFlowContext, base));
                ElementState.restore(busStates);
            } else {
                slackDistribution = Optional.empty();
            }
            generationSlackDistributions.put(List.copyOf(injectionActionIds), slackDistribution);
        }
        return slackDistribution.orElse(null);
    }

    /**
     * True if the target vector is linear with the changes of the actions: phase shifts never change the balance, and a
     * generation change is distributed on the loads in proportion to it, the participation of the loads not depending on
     * the generation. It is not the case when the slack is distributed on the generators (limits, participation
     * depending on the generation), nor for load and HVDC actions.
     */
    private static boolean isSlackDistributionLinear(DcLoadFlowParameters parameters, List<LfAction> actions) {
        boolean hasGeneratorActions = false;
        for (LfAction action : actions) {
            if (action instanceof LfLoadAction || action instanceof LfHvdcAction) {
                return false;
            }
            hasGeneratorActions |= action instanceof LfGeneratorAction;
        }
        return !hasGeneratorActions
                || !parameters.isDistributedSlack()
                || parameters.getBalanceType() == LoadFlowParameters.BalanceType.PROPORTIONAL_TO_LOAD;
    }

    /**
     * The change of target P of each generator, once the generator actions are applied one after the other.
     */
    private static Map<LfGenerator, Double> getGenerationChanges(List<LfAction> actions) {
        Map<LfGenerator, Double> newTargetPs = new LinkedHashMap<>();
        for (LfAction action : actions) {
            if (action instanceof LfGeneratorAction generatorAction && generatorAction.isValid() && !generatorAction.getGenerator().isDisabled()) {
                LfGenerator generator = generatorAction.getGenerator();
                newTargetPs.put(generator, generatorAction.getNewTargetP(newTargetPs.getOrDefault(generator, generator.getTargetP())));
            }
        }
        newTargetPs.replaceAll((generator, newTargetP) -> newTargetP - generator.getTargetP());
        return newTargetPs;
    }

    private double[] getUnitTargetStates(int column, ReportNode reportNode) {
        return unitTargetStates.computeIfAbsent(column, c -> {
            double[] unitTargetVector = new double[loadFlowContext.getEquationSystem().getIndex().getColumnCount()];
            unitTargetVector[c] = 1;
            WoodburyEngine.solveDc(unitTargetVector, loadFlowContext, reportNode);
            return unitTargetVector;
        });
    }

    /**
     * The states for 1 per unit of slack distributed on the participating loads which are not disabled.
     */
    private static double[] computeSlackDistributionStates(DcLoadFlowContext loadFlowContext, List<ParticipatingElement> participatingElements,
                                                           DisabledNetwork disabledNetwork, ReportNode reportNode) {
        double[] targetVector = new double[loadFlowContext.getEquationSystem().getIndex().getColumnCount()];
        double participationSum = 0;
        for (ParticipatingElement participatingElement : participatingElements) {
            LfBus bus = participatingElement.getLfBus();
            if (!(participatingElement.getElement() instanceof LfLoad load) || bus.isDisabled() || disabledNetwork.getBuses().contains(bus)) {
                continue;
            }
            // as in the target P of the bus, the load is weighted by the constant term of its load model
            double participation = participatingElement.getFactor()
                    * load.getLoadModel().flatMap(loadModel -> loadModel.getExpTermP(0).map(LfLoadModel.ExpTerm::c)).orElse(1d);
            participationSum += participation;
            loadFlowContext.getEquationSystem().getEquation(bus.getNum(), DcEquationType.BUS_TARGET_P)
                    .filter(Equation::isActive)
                    .ifPresent(equation -> targetVector[equation.getColumn()] += participation);
        }
        if (participationSum != 0) {
            for (int column = 0; column < targetVector.length; column++) {
                targetVector[column] /= participationSum;
            }
            WoodburyEngine.solveDc(targetVector, loadFlowContext, reportNode);
        }
        return targetVector;
    }

    private static void addStates(double[] states, double coefficient, double[] unitStates) {
        if (coefficient != 0) {
            for (int row = 0; row < states.length; row++) {
                states[row] += coefficient * unitStates[row];
            }
        }
    }

    /**
     * The target vector of the DC load flow, see {@link WoodburyEngine#computeTargetVector}. The LF network is restored.
     */
    private static double[] computeTargetVector(DcLoadFlowContext loadFlowContext, List<ParticipatingElement> participatingElements,
                                                DisabledNetwork disabledNetwork, List<LfAction> actions) {
        List<BusState> busStates = saveBusStates(loadFlowContext, participatingElements, actions);

        double[] targetVector = WoodburyEngine.computeTargetVector(loadFlowContext, disabledNetwork, actions);

        if (!busStates.isEmpty()) {
            ElementState.restore(busStates);
        }
        return targetVector;
    }

    /**
     * The slack distribution mutates the participating buses, and the generator/load actions mutate their target P.
     * Save those buses so the base network is restored for the next state.
     */
    private static List<BusState> saveBusStates(DcLoadFlowContext loadFlowContext, List<ParticipatingElement> participatingElements, List<LfAction> actions) {
        DcLoadFlowParameters parameters = loadFlowContext.getParameters();
        Set<LfBus> busesToSave = new LinkedHashSet<>();
        if (parameters.isDistributedSlack()) {
            participatingElements.forEach(participatingElement -> busesToSave.add(participatingElement.getLfBus()));
        }
        actions.stream().filter(LfGeneratorAction.class::isInstance).map(action -> ((LfGeneratorAction) action).getGenerator().getBus()).filter(Objects::nonNull).forEach(busesToSave::add);
        actions.stream().filter(LfLoadAction.class::isInstance).map(action -> ((LfLoadAction) action).getLfLoad().getBus()).filter(Objects::nonNull).forEach(busesToSave::add);
        actions.stream().filter(LfHvdcAction.class::isInstance).map(action -> ((LfHvdcAction) action).getLfHvdc()).filter(Objects::nonNull)
                .flatMap(hvdc -> Stream.of(hvdc.getBus1(), hvdc.getBus2())).filter(Objects::nonNull).forEach(busesToSave::add);
        return busesToSave.isEmpty() ? Collections.emptyList() : ElementState.save(busesToSave, BusState::save);
    }
}
