/**
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 * SPDX-License-Identifier: MPL-2.0
 */
package com.powsybl.openloadflow.dc.fastdc;

import com.powsybl.commons.PowsyblException;
import com.powsybl.commons.report.ReportNode;
import com.powsybl.math.matrix.DenseMatrix;
import com.powsybl.math.matrix.LUDecomposition;
import com.powsybl.openloadflow.dc.DcLoadFlowContext;
import com.powsybl.openloadflow.dc.DcLoadFlowParameters;
import com.powsybl.openloadflow.dc.equations.AbstractClosedBranchDcFlowEquationTerm;
import com.powsybl.openloadflow.dc.equations.DcEquationSystemCreationParameters;
import com.powsybl.openloadflow.dc.equations.DcEquationType;
import com.powsybl.openloadflow.dc.equations.DcVariableType;
import com.powsybl.openloadflow.equations.Equation;
import com.powsybl.openloadflow.equations.Variable;
import com.powsybl.openloadflow.network.*;
import com.powsybl.openloadflow.network.action.AbstractLfBranchAction;
import com.powsybl.openloadflow.network.action.AbstractLfTapChangerAction;
import com.powsybl.openloadflow.network.action.LfAction;
import com.powsybl.openloadflow.network.action.LfGeneratorAction;
import com.powsybl.openloadflow.network.action.LfHvdcAction;
import com.powsybl.openloadflow.network.action.LfLoadAction;

import java.util.*;

import static com.powsybl.openloadflow.dc.DcLoadFlowEngine.distributeSlack;
import static com.powsybl.openloadflow.dc.DcLoadFlowEngine.solve;

/**
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 * @author Gaël Macherel {@literal <gael.macherel@artelys.com>}
 * @author Pierre Arvy {@literal <pierre.arvy@artelys.com}
 */
public class WoodburyEngine {

    private final DcEquationSystemCreationParameters creationParameters;

    // contingency elements: lost branches (ComputedContingencyElement) and lost HVDC AC emulation droop couplings
    // (ComputedHvdcAcEmulationElement), all indexed in the same contingenciesStates matrix
    private final List<? extends ComputedElement> contingencyElements;

    private final DenseMatrix contingenciesStates;

    // +1 -1 states of the HVDC AC emulation elements (they are computed separately from the branch contingency elements)
    private final DenseMatrix hvdcStates;

    private final List<ComputedElement> actionElements;

    private final DenseMatrix actionsStates;

    public WoodburyEngine(DcEquationSystemCreationParameters creationParameters, List<? extends ComputedElement> contingencyElements,
                          DenseMatrix contingenciesStates) {
        this(creationParameters, contingencyElements, contingenciesStates, DenseMatrix.EMPTY, Collections.emptyList(), DenseMatrix.EMPTY);
    }

    public WoodburyEngine(DcEquationSystemCreationParameters creationParameters, List<? extends ComputedElement> contingencyElements,
                          DenseMatrix contingenciesStates, List<ComputedElement> actionElements, DenseMatrix actionsStates) {
        this(creationParameters, contingencyElements, contingenciesStates, DenseMatrix.EMPTY, actionElements, actionsStates);
    }

    /**
     * @param contingencyElements lost branches ({@link ComputedContingencyElement}, states in {@code contingenciesStates})
     *                            and lost HVDC AC emulation droop couplings ({@link ComputedHvdcAcEmulationElement}, states
     *                            in {@code hvdcStates})
     */
    public WoodburyEngine(DcEquationSystemCreationParameters creationParameters, List<? extends ComputedElement> contingencyElements,
                          DenseMatrix contingenciesStates, DenseMatrix hvdcStates, List<ComputedElement> actionElements, DenseMatrix actionsStates) {
        this.creationParameters = Objects.requireNonNull(creationParameters);
        this.contingencyElements = Objects.requireNonNull(contingencyElements);
        this.contingenciesStates = Objects.requireNonNull(contingenciesStates);
        this.hvdcStates = Objects.requireNonNull(hvdcStates);
        this.actionElements = Objects.requireNonNull(actionElements);
        this.actionsStates = Objects.requireNonNull(actionsStates);
    }

    /**
     * A simplified version of DcLoadFlowEngine that supports on the fly bus and branch disabling.
     * Note that it does not update the state vector and the network at the end (because we don't need it to just evaluate a few equations).
     */
    public static double[] runDcLoadFlowWithModifiedTargetVector(DcLoadFlowContext loadFlowContext, DisabledNetwork disabledNetwork, ReportNode reportNode) {
        return runDcLoadFlowWithModifiedTargetVector(loadFlowContext, disabledNetwork, Collections.emptyList(), reportNode);
    }

    /**
     * A simplified version of DcLoadFlowEngine that supports on the fly bus and branch disabling, and pst actions.
     * Note that it does not update the state vector and the network at the end (because we don't need it to just evaluate a few equations).
     */
    public static double[] runDcLoadFlowWithModifiedTargetVector(DcLoadFlowContext loadFlowContext, DisabledNetwork disabledNetwork, List<LfAction> lfActions, ReportNode reportNode) {
        double[] targetVectorArray = computeTargetVector(loadFlowContext, disabledNetwork, lfActions);
        getPhaseShiftTargets(loadFlowContext, disabledNetwork, lfActions).forEach((column, a1) -> targetVectorArray[column] = a1);
        solveDc(targetVectorArray, loadFlowContext, reportNode);
        return targetVectorArray; // now contains dx
    }

    /**
     * Solves the DC system: the given second member is replaced by the solution.
     */
    public static void solveDc(double[] targetVectorArray, DcLoadFlowContext loadFlowContext, ReportNode reportNode) {
        boolean succeeded = solve(targetVectorArray, loadFlowContext.getJacobianMatrix(), reportNode);
        if (!succeeded) {
            throw new PowsyblException("DC solver failed");
        }
    }

    /**
     * The target vector of the DC load flow, once the generator, load and HVDC actions are applied, the slack is
     * distributed on the remaining buses, and the injections of the disabled buses and of the lost HVDC lines are removed.
     * The phase shifts are the ones of the network: the ones of the disabled branches and of the tap changer actions
     * are given by {@link #getPhaseShiftTargets}.
     * The network is modified (slack distribution, injection actions): restoring it is the caller's responsibility.
     */
    public static double[] computeTargetVector(DcLoadFlowContext loadFlowContext, DisabledNetwork disabledNetwork, List<LfAction> lfActions) {
        Collection<LfBus> remainingBuses;
        if (disabledNetwork.getBuses().isEmpty()) {
            remainingBuses = loadFlowContext.getNetwork().getBuses();
        } else {
            remainingBuses = new LinkedHashSet<>(loadFlowContext.getNetwork().getBuses());
            remainingBuses.removeAll(disabledNetwork.getBuses());
        }

        DcLoadFlowParameters parameters = loadFlowContext.getParameters();

        // apply generator/load (injection) actions on the network before distributing the slack, so that the slack
        // induced by the injection change is distributed over the participating elements exactly as in a full DC load
        // flow (the target vector listens to these network changes). As for the slack distribution itself, restoring the
        // network state modified here is the caller's responsibility.
        applyInjectionActions(loadFlowContext, lfActions);

        if (parameters.isDistributedSlack()) {
            distributeSlack(loadFlowContext.getNetwork(), remainingBuses, parameters.getBalanceType(), parameters.getNetworkParameters().isUseActiveLimits());
        }

        // we need to copy the target array because:
        //  - in case of disabled buses or branches some elements could be overwritten to zero
        //  - JacobianMatrix.solveTransposed take as an input the second member and reuse the array
        //    to fill with the solution
        // so we need to copy to later the target as it is and reusable for next run
        var targetVectorArray = loadFlowContext.getTargetVector().getArray().clone();

        if (!disabledNetwork.getBuses().isEmpty()) {
            // set buses injections and transformers to 0
            disabledNetwork.getBuses().stream()
                    .flatMap(lfBus -> loadFlowContext.getEquationSystem().getEquation(lfBus.getNum(), DcEquationType.BUS_TARGET_P).stream())
                    .map(Equation::getColumn)
                    .forEach(column -> targetVectorArray[column] = 0);
        }

        removeLostHvdcInjections(loadFlowContext, disabledNetwork, targetVectorArray);

        return targetVectorArray;
    }

    /**
     * Applies the generator, load and HVDC actions on the LF network: restoring it is the caller's responsibility.
     */
    public static void applyInjectionActions(DcLoadFlowContext loadFlowContext, List<LfAction> lfActions) {
        LfNetworkParameters networkParameters = loadFlowContext.getParameters().getNetworkParameters();
        lfActions.stream().filter(LfGeneratorAction.class::isInstance).map(LfGeneratorAction.class::cast)
                .forEach(action -> action.apply(loadFlowContext.getNetwork(), null, networkParameters));
        lfActions.stream().filter(LfLoadAction.class::isInstance).map(LfLoadAction.class::cast)
                .forEach(action -> action.apply(loadFlowContext.getNetwork(), null, networkParameters));
        // an HVDC action changing the active power set point of a line which is not operated in AC emulation changes
        // the injections of its converter stations
        lfActions.stream().filter(LfHvdcAction.class::isInstance).map(LfHvdcAction.class::cast)
                .forEach(action -> {
                    if (action.disablesAcEmulation()) {
                        throw new PowsyblException("Hvdc action " + action.getId() + ": disabling AC emulation is not supported in DC");
                    }
                    action.apply(loadFlowContext.getNetwork(), null, networkParameters);
                });
    }

    /**
     * Removes from the target vector the injections of the HVDC lines in AC emulation which are lost.
     */
    public static void removeLostHvdcInjections(DcLoadFlowContext loadFlowContext, DisabledNetwork disabledNetwork, double[] targetVectorArray) {
        if (!disabledNetwork.getHvdcs().isEmpty()) {
            // an HVDC line in AC emulation (linear mode) injects the constant term p0 of its droop law in the target vector
            // through the right-hand side of its flow equation terms: when the line is lost, this injection is removed
            // (the droop coupling itself is removed through the Woodbury formula, see ComputedHvdcAcEmulationElement)
            for (LfHvdc hvdc : disabledNetwork.getHvdcs()) {
                if (!hvdc.isAcEmulation()) {
                    continue;
                }
                for (var term : loadFlowContext.getEquationSystem().getEquationTerms(ElementType.HVDC, hvdc.getNum())) {
                    var equation = term.getEquation();
                    LfBus bus = loadFlowContext.getNetwork().getBus(equation.getElementNum());
                    if (term.isActive() && term.hasRhs() && equation.isActive() && !disabledNetwork.getBuses().contains(bus)) {
                        targetVectorArray[equation.getColumn()] += term.rhs();
                    }
                }
            }
        }
    }

    /**
     * The phase shifts which differ from the ones of the network, by column of the target vector: zero for the phase
     * tap changers which are disabled, by the contingency or by an action, and the new phase shift for the ones moved
     * by an action.
     */
    public static Map<Integer, Double> getPhaseShiftTargets(DcLoadFlowContext loadFlowContext, DisabledNetwork disabledNetwork, List<LfAction> lfActions) {
        Map<Integer, Double> phaseShiftTargets = new LinkedHashMap<>();
        // set transformer phase shift to new shifting value
        for (LfAction lfAction : lfActions) {
            if (lfAction instanceof AbstractLfTapChangerAction<?> tapChangerAction && tapChangerAction.getChange() != null) {
                var tapPositionChange = tapChangerAction.getChange();
                loadFlowContext.getEquationSystem().getEquation(tapPositionChange.getBranch().getNum(), DcEquationType.BRANCH_TARGET_ALPHA1)
                        .ifPresent(equation -> phaseShiftTargets.put(equation.getColumn(), tapPositionChange.getNewPiModel().getA1()));
            }
        }
        // set transformer phase shift to 0, after the new shifting values: a phase tap changer moved by an action is
        // disabled all the same when the contingency trips it
        for (LfBranch lfBranch : disabledNetwork.getBranches()) {
            loadFlowContext.getEquationSystem().getEquation(lfBranch.getNum(), DcEquationType.BRANCH_TARGET_ALPHA1)
                    .ifPresent(equation -> phaseShiftTargets.put(equation.getColumn(), 0d));
        }
        // set transformer phase shift to 0 for disabled phase tap changers by actions
        for (LfAction lfAction : lfActions) {
            if (lfAction instanceof AbstractLfBranchAction<?> branchAction && branchAction.getDisabledBranches() != null) {
                for (LfBranch lfBranch : branchAction.getDisabledBranches()) {
                    loadFlowContext.getEquationSystem().getEquation(lfBranch.getNum(), DcEquationType.BRANCH_TARGET_ALPHA1)
                            .ifPresent(equation -> phaseShiftTargets.put(equation.getColumn(), 0d));
                }
            }
        }
        return phaseShiftTargets;
    }

    private double calculatePower(LfBranch lfBranch) {
        return calculatePower(lfBranch.getPiModel());
    }

    private double calculatePower(PiModel piModel) {
        return AbstractClosedBranchDcFlowEquationTerm.computePower(creationParameters.isUseTransformerRatio(), creationParameters.getDcApproximationType(), piModel);
    }

    /**
     * Returns the value of the right-hand side member, associated with the linear system to be solved in order to compute
     * the flow transfer factors.
     */
    private double getAlphaRhsValue(DenseMatrix states, ComputedElement element, int columnState, boolean factorStates) {
        double newAlpha = 0;
        if (factorStates) {
            // a factor state is the variation of the angles for a variation of the variable of the factor: the phase
            // shift of the element does not vary, unless it is the variable of the factor. In this case, its variation
            // is in the state.
            if (element instanceof ComputedTapPositionChangeElement tapPositionChangeElement) {
                Variable<DcVariableType> a1Var = tapPositionChangeElement.getLfBranchEquation().getA1Var();
                if (a1Var != null && a1Var.getRow() != -1) {
                    newAlpha = states.get(a1Var.getRow(), columnState);
                }
            }
        } else if (element instanceof ComputedTapPositionChangeElement computedTapPositionChangeElement) {
            TapPositionChange tapPositionChange = computedTapPositionChangeElement.getTapPositionChange();
            PiModel newPiModel = tapPositionChange.getNewPiModel();
            newAlpha = newPiModel.getA1();
        } else if (element instanceof ComputedSwitchBranchElement switchElement && switchElement.isEnabled()
                && switchElement.getLfBranch().isDisabled()) {
            // when closing a branch that is currently disabled (absent from the base flow states), and if it is a phase
            // shifting transformer, its phase shift must be injected the same way a tap position change injects the new
            // phase shift. When the branch is already enabled in the base flow states (e.g. in fast DC sensitivity
            // analysis), its phase shift is already accounted for and must not be added again.
            newAlpha = switchElement.getLfBranch().getPiModel().getA1();
        }
        return states.get(element.getPh1VarRow(), columnState) - states.get(element.getPh2VarRow(), columnState) + newAlpha;
    }

    /**
     * Returns the value on the diagonal of the alpha matrix: the inverse of the power change of the element.
     * For a lost branch or a lost HVDC AC emulation droop coupling (virtual branch of power k), it is the inverse of the
     * power. For an action it depends on the type of change.
     */
    private double computeDeltaXForDiagonalValues(ComputedElement element) {
        if (element instanceof ComputedHvdcAcEmulationElement hvdcElement) {
            return 1d / hvdcElement.getPower();
        } else if (element instanceof ComputedContingencyElement contingencyElement) {
            return 1d / calculatePower(contingencyElement.getLfBranch());
        }
        double oldPower = 0;
        double newPower = 0;
        // if tap position change, the power transiting on the branch might have changed
        if (element instanceof ComputedTapPositionChangeElement tapChangeElement) {
            TapPositionChange tapPositionChange = tapChangeElement.getTapPositionChange();
            newPower = calculatePower(tapPositionChange.getNewPiModel());
            oldPower = calculatePower(tapChangeElement.getLfBranch());
        } else if (element instanceof ComputedSwitchBranchElement switchElement) {
            // if enabled, power is now transiting on the branch
            if (switchElement.isEnabled()) {
                newPower = calculatePower(switchElement.getLfBranch());
                // if disabled, no power is transiting on the branch anymore
            } else {
                oldPower = calculatePower(switchElement.getLfBranch());
            }
        } else {
            throw new IllegalStateException("Unexpected computed element type: " + element.getClass().getSimpleName());
        }
        return 1d / (oldPower - newPower);
    }

    private DenseMatrix getStates(ComputedElement element) {
        if (element instanceof ComputedContingencyElement) {
            return contingenciesStates;
        } else if (element instanceof ComputedHvdcAcEmulationElement) {
            return hvdcStates;
        }
        return actionsStates;
    }

    /**
     * Returns the value of the matrix associated with the linear system to be solved in order to compute the flow transfer factors.
     * The element of the row gives the angle variables (and the diagonal power change), the element of the column gives
     * the +1/-1 states to read.
     */
    private double getAlphaMatrixValue(ComputedElement rowElement, ComputedElement columnElement, boolean onDiagonal) {
        double deltaX = onDiagonal ? computeDeltaXForDiagonalValues(rowElement) : 0d;
        DenseMatrix states = getStates(columnElement);
        return deltaX - (states.get(rowElement.getPh1VarRow(), columnElement.getComputedElementIndex())
                - states.get(rowElement.getPh2VarRow(), columnElement.getComputedElementIndex()));
    }

    /**
     * Compute the flow transfer factors needed to calculate the post-contingency state values.
     */
    private void setAlphas(DenseMatrix states, int columnState) {
        setAlphas(states, columnState, false);
    }

    private void setAlphas(DenseMatrix states, int columnState, boolean factorStates) {
        if (contingencyElements.size() + actionElements.size() == 1) {
            ComputedElement element = actionElements.isEmpty() ? contingencyElements.iterator().next()
                    : actionElements.iterator().next();

            // we solve a*alpha = b
            double a = getAlphaMatrixValue(element, element, true);
            double b = getAlphaRhsValue(states, element, columnState, factorStates);
            element.setAlphaForWoodburyComputation(b / a);
        } else {
            // set local indexes of computed elements to use them in small matrix computation
            // contingency elements first, then action elements
            List<ComputedElement> allElements = new ArrayList<>(contingencyElements.size() + actionElements.size());
            allElements.addAll(contingencyElements);
            allElements.addAll(actionElements);
            ComputedElement.setLocalIndexes(allElements);
            int size = allElements.size();
            DenseMatrix rhs = new DenseMatrix(size, 1);
            DenseMatrix matrix = new DenseMatrix(size, size);

            for (ComputedElement rowElement : allElements) {
                int i = rowElement.getLocalIndex();
                rhs.set(i, 0, getAlphaRhsValue(states, rowElement, columnState, factorStates));
                for (ComputedElement columnElement : allElements) {
                    int j = columnElement.getLocalIndex();
                    matrix.set(i, j, getAlphaMatrixValue(rowElement, columnElement, i == j));
                }
            }
            try (LUDecomposition lu = matrix.decomposeLU()) {
                lu.solve(rhs); // rhs now contains state matrix
            }
            allElements.forEach(element -> element.setAlphaForWoodburyComputation(rhs.get(element.getLocalIndex(), 0)));
        }
    }

    /**
     * Calculate post-contingency states values by modifying pre-contingency states values, using some flow transfer factors (alphas).
     */
    public void toPostContingencyStates(DenseMatrix preContingencyStates) {
        Objects.requireNonNull(preContingencyStates);

        for (int columnIndex = 0; columnIndex < preContingencyStates.getColumnCount(); columnIndex++) {
            setAlphas(preContingencyStates, columnIndex);
            for (int rowIndex = 0; rowIndex < preContingencyStates.getRowCount(); rowIndex++) {
                double postContingencyValue = preContingencyStates.get(rowIndex, columnIndex);
                for (ComputedElement contingencyElement : contingencyElements) {
                    postContingencyValue += contingencyElement.getAlphaForWoodburyComputation()
                            * getStates(contingencyElement).get(rowIndex, contingencyElement.getComputedElementIndex());
                }
                preContingencyStates.set(rowIndex, columnIndex, postContingencyValue);
            }
        }
    }

    /**
     * Calculate post-contingency and post-actions states values by modifying pre-contingency states values, using some flow transfer factors (alphas).
     */
    public void toPostContingencyAndOperatorStrategyStates(DenseMatrix preContingencyStates) {
        toPostContingencyAndOperatorStrategyStates(preContingencyStates, false);
    }

    /**
     * Same as {@link #toPostContingencyAndOperatorStrategyStates(DenseMatrix)} for factor states (variation of the
     * angles for a variation of the variable of a sensitivity factor): the new phase shift of a tap position action is
     * part of the flow states only.
     */
    public void toPostContingencyAndOperatorStrategyFactorStates(DenseMatrix preContingencyFactorStates) {
        toPostContingencyAndOperatorStrategyStates(preContingencyFactorStates, true);
    }

    /**
     * Same as {@link #toPostContingencyAndOperatorStrategyStates(DenseMatrix)}, for the given rows only (all of them if
     * null): the other rows keep their pre-contingency values. When only the flows of a few branches are needed, it
     * avoids updating the angles of the whole network.
     */
    public void toPostContingencyAndOperatorStrategyStates(DenseMatrix preContingencyStates, int[] rows) {
        toPostContingencyAndOperatorStrategyStates(preContingencyStates, false, rows);
    }

    /**
     * Same as {@link #toPostContingencyAndOperatorStrategyFactorStates(DenseMatrix)}, for the given rows only (all of
     * them if null).
     */
    public void toPostContingencyAndOperatorStrategyFactorStates(DenseMatrix preContingencyFactorStates, int[] rows) {
        toPostContingencyAndOperatorStrategyStates(preContingencyFactorStates, true, rows);
    }

    private void toPostContingencyAndOperatorStrategyStates(DenseMatrix preContingencyStates, boolean factorStates, int[] rows) {
        if (rows == null) {
            toPostContingencyAndOperatorStrategyStates(preContingencyStates, factorStates);
            return;
        }
        Objects.requireNonNull(preContingencyStates);
        for (int columnIndex = 0; columnIndex < preContingencyStates.getColumnCount(); columnIndex++) {
            // the alphas of a column are computed from its pre-contingency values, before any of its rows is updated
            setAlphas(preContingencyStates, columnIndex, factorStates);
            for (int rowIndex : rows) {
                double postContingencyAndOperatorStrategyValue = preContingencyStates.get(rowIndex, columnIndex);
                postContingencyAndOperatorStrategyValue = addToPostContingencyAndOperatorStrategyValue(postContingencyAndOperatorStrategyValue, rowIndex);
                preContingencyStates.set(rowIndex, columnIndex, postContingencyAndOperatorStrategyValue);
            }
        }
    }

    private void toPostContingencyAndOperatorStrategyStates(DenseMatrix preContingencyStates, boolean factorStates) {
        Objects.requireNonNull(preContingencyStates);
        for (int columnIndex = 0; columnIndex < preContingencyStates.getColumnCount(); columnIndex++) {
            setAlphas(preContingencyStates, columnIndex, factorStates);
            for (int rowIndex = 0; rowIndex < preContingencyStates.getRowCount(); rowIndex++) {
                double postContingencyAndOperatorStrategyValue = preContingencyStates.get(rowIndex, columnIndex);
                postContingencyAndOperatorStrategyValue = addToPostContingencyAndOperatorStrategyValue(postContingencyAndOperatorStrategyValue, rowIndex);
                preContingencyStates.set(rowIndex, columnIndex, postContingencyAndOperatorStrategyValue);
            }
        }
    }

    public void toPostContingencyAndOperatorStrategyStates(double[] preContingencyStates) {
        Objects.requireNonNull(preContingencyStates);
        setAlphas(new DenseMatrix(preContingencyStates.length, 1, preContingencyStates), 0);
        for (int rowIndex = 0; rowIndex < preContingencyStates.length; rowIndex++) {
            double postContingencyAndOperatorStrategyValue = preContingencyStates[rowIndex];
            postContingencyAndOperatorStrategyValue = addToPostContingencyAndOperatorStrategyValue(postContingencyAndOperatorStrategyValue, rowIndex);
            preContingencyStates[rowIndex] = postContingencyAndOperatorStrategyValue;
        }
    }

    private double addToPostContingencyAndOperatorStrategyValue(double postContingencyAndOperatorStrategyValue, int rowIndex) {
        double updatedPostContingencyAndOperatorStrategyValue = postContingencyAndOperatorStrategyValue;
        for (ComputedElement contingencyElement : contingencyElements) {
            updatedPostContingencyAndOperatorStrategyValue += contingencyElement.getAlphaForWoodburyComputation()
                    * getStates(contingencyElement).get(rowIndex, contingencyElement.getComputedElementIndex());
        }
        for (ComputedElement actionElement : actionElements) {
            updatedPostContingencyAndOperatorStrategyValue += actionElement.getAlphaForWoodburyComputation()
                    * actionsStates.get(rowIndex, actionElement.getComputedElementIndex());
        }
        return updatedPostContingencyAndOperatorStrategyValue;
    }
}
