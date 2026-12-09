/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Contributor acknowledgements are maintained in the CONTRIBUTORS file at the project root.
 */
package org.rumbledb.runtime.flwor.clauses;

import java.io.Serial;
import java.math.BigDecimal;
import java.util.*;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;

import lombok.extern.log4j.Log4j2;

import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.DynamicContext.VariableDependency;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.JobWithinAJobException;
import org.rumbledb.exceptions.UnsupportedFeatureException;
import org.rumbledb.expressions.ExecutionMode;
import org.rumbledb.expressions.flowr.FLWOR_CLAUSES;
import org.rumbledb.runtime.CommaExpressionIterator;
import org.rumbledb.runtime.TupleRuntimePlan;
import org.rumbledb.runtime.cursor.AbstractLocalCursor;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.dataframe.ItemRuntimeDataFrameFactory;
import org.rumbledb.runtime.flwor.FLWORSchema;
import org.rumbledb.runtime.flwor.FlworDataFrame;
import org.rumbledb.runtime.flwor.FlworDataFrameColumn;
import org.rumbledb.runtime.flwor.FlworDataFrameColumn.ColumnFormat;
import org.rumbledb.runtime.flwor.FlworDataFrameUtils;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.flwor.tuple.FlworTuple;
import org.rumbledb.runtime.flwor.udfs.ExpressionEvaluationUDF;
import org.rumbledb.runtime.flwor.udfs.GenericLetClauseUDF;
import org.rumbledb.runtime.flwor.udfs.GroupClauseSerializeAggregateResultsUDF;
import org.rumbledb.runtime.flwor.udfs.HashUDF;
import org.rumbledb.runtime.logics.AndOperationIterator;
import org.rumbledb.runtime.misc.ComparisonIterator;
import org.rumbledb.runtime.navigation.PredicateIterator;
import org.rumbledb.runtime.plan.DataFrameRuntimePlan;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.primary.ArrayRuntimeIterator;
import org.rumbledb.runtime.primary.VariableReferenceIterator;
import org.rumbledb.spark.SparkSessionManager;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.ItemType;
import org.rumbledb.types.SequenceType;
import org.rumbledb.types.TypeMappings;

@Log4j2
public class LetClauseIterator extends TupleRuntimePlan implements DataFrameRuntimePlan<FlworTuple> {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Name variableName; // for efficient use in local iteration
    private final SequenceType sequenceType;
    private final ItemRuntimePlan assignmentIterator;

    public LetClauseIterator(
            TupleRuntimePlan child,
            Name variableName,
            SequenceType sequenceType,
            ItemRuntimePlan assignmentIterator,
            RuntimeStaticContext staticContext) {
        super(child, staticContext);
        this.variableName = variableName;
        this.sequenceType = sequenceType;
        this.assignmentIterator = assignmentIterator;
    }

    @Override
    public Cursor<FlworTuple> createNativeCursor(DynamicContext context) {
        return new LetLocalCursor(
                this.child,
                this.variableName,
                this.assignmentIterator,
                getEvaluationDepthLimit(),
                getConfiguration(),
                context,
                getMetadata());
    }

    private static final class LetLocalCursor extends AbstractLocalCursor<FlworTuple> {

        private final TupleRuntimePlan childPlan;
        private final Name variableName;
        private final ItemRuntimePlan assignmentPlan;
        private final int evaluationDepthLimit;
        private final RumbleConfiguration configuration;
        private final DynamicContext context;
        private final ExceptionMetadata metadata;
        private Cursor<FlworTuple> childCursor;
        private DynamicContext tupleContext;
        private FlworTuple nextTuple;
        private boolean startingClause;

        private LetLocalCursor(
                TupleRuntimePlan childPlan,
                Name variableName,
                ItemRuntimePlan assignmentPlan,
                int evaluationDepthLimit,
                RumbleConfiguration configuration,
                DynamicContext context,
                ExceptionMetadata metadata) {
            super(metadata);
            this.childPlan = childPlan;
            this.variableName = variableName;
            this.assignmentPlan = assignmentPlan;
            this.evaluationDepthLimit = evaluationDepthLimit;
            this.configuration = configuration;
            this.context = context;
            this.metadata = metadata;
        }

        @Override
        protected void openLocal() {
            this.startingClause = this.childPlan == null || this.evaluationDepthLimit == 0;
            if (this.startingClause) {
                this.tupleContext = this.context;
                this.nextTuple = generateTuple(null);
                return;
            }
            this.childCursor = this.childPlan.createNativeCursor(this.context);
            this.tupleContext = new DynamicContext(this.context);
            advance();
        }

        private void advance() {
            if (!this.childCursor.hasNext()) {
                this.nextTuple = null;
                return;
            }
            FlworTuple inputTuple = this.childCursor.next();
            this.tupleContext.getVariableValues().removeAllVariables();
            this.tupleContext.getVariableValues().setBindingsFromTuple(inputTuple, this.metadata);
            this.nextTuple = generateTuple(inputTuple);
        }

        private FlworTuple generateTuple(FlworTuple inputTuple) {
            FlworTuple result = inputTuple == null ? new FlworTuple(this.configuration) : new FlworTuple(inputTuple);
            if (this.assignmentPlan.getRuntimeStaticContext().getExecutionMode().isDataFrame()) {
                result.putValue(
                        this.variableName,
                        ItemRuntimeDataFrameFactory.INSTANCE.fromPlan(this.assignmentPlan, this.tupleContext));
                this.tupleContext = new DynamicContext(this.context);
            } else if (this.assignmentPlan
                    .getRuntimeStaticContext()
                    .getExecutionMode()
                    .isRDDOrDataFrame()) {
                result.putValue(this.variableName, this.assignmentPlan.getRDD(this.tupleContext));
                this.tupleContext = new DynamicContext(this.context);
            } else {
                result.putValue(this.variableName, this.assignmentPlan.materialize(this.tupleContext));
            }
            return result;
        }

        @Override
        protected boolean hasNextLocal() {
            return this.nextTuple != null;
        }

        @Override
        protected FlworTuple nextLocal() {
            if (this.nextTuple == null) {
                throw invalidState("No more let-clause tuples are available.");
            }
            FlworTuple result = this.nextTuple;
            if (this.startingClause) {
                this.nextTuple = null;
            } else {
                advance();
            }
            return result;
        }

        @Override
        protected void closeLocal() {
            if (this.childCursor != null) {
                this.childCursor.close();
                this.childCursor = null;
            }
            this.tupleContext = null;
            this.nextTuple = null;
        }
    }

    @Override
    public FlworDataFrame createNativeDataFrame(DynamicContext context) {
        if (this.child != null && this.evaluationDepthLimit != 0) {
            FlworDataFrame df = (FlworDataFrame) this.child.getDataFrame(context);

            if (!this.outputTupleProjection.containsKey(this.variableName)) {
                return df;
            }

            if (this.assignmentIterator
                    .getRuntimeStaticContext()
                    .getExecutionMode()
                    .isRDDOrDataFrame()) {
                return getDataFrameAsJoin(context, this.outputTupleProjection, df);
            }

            FLWORSchema inputBindings = df.getSchema();
            FLWORSchema outputSchema = new FLWORSchema(inputBindings);
            outputSchema.removeVariable(this.variableName);
            outputSchema = outputSchema.project(this.outputTupleProjection, true);
            Dataset<Row> result = bindLetVariableInDataFrame(
                    df.getDataFrame(),
                    this.variableName,
                    this.sequenceType,
                    this.assignmentIterator,
                    context,
                    (this.child == null || this.evaluationDepthLimit == 0)
                            ? Collections.emptyList()
                            : new ArrayList<Name>(this.child.getOutputTupleVariableNames()),
                    this.outputTupleProjection,
                    false,
                    getConfiguration(),
                    outputSchema.getColumns(),
                    inputBindings);

            outputSchema.replaceVariable(
                    this.variableName,
                    this.sequenceType != null
                            ? this.sequenceType
                            : this.assignmentIterator.getRuntimeStaticContext().getStaticType(),
                    FlworDataFrameUtils.getColumnBindings(this.variableName, result.schema()));
            return new FlworDataFrame(result, outputSchema);
        }
        throw new RuntimeException(
                "Unexpected program state reached. Initial let clauses are always locally executed.");
    }

    public FlworDataFrame getDataFrameAsJoin(
            DynamicContext context,
            Map<Name, DynamicContext.VariableDependency> parentProjection,
            FlworDataFrame childDF) {
        // We try to detect an equi-join.

        // Is this a predicate expression?
        if (!(this.assignmentIterator instanceof PredicateIterator predicateAssignmentIterator)) {
            throw new JobWithinAJobException(
                    "A let clause expression cannot produce a big sequence of items for a big number of tuples, as this would lead to a data flow explosion. Rumble is able to handle large scale left outer joins, but this requires the let expression to be a predicate expression, the left-hand-side of which is independent from the previous variables of the current FLWOR expression.",
                    getMetadata());
        }

        ItemRuntimePlan sequenceIterator = predicateAssignmentIterator.sequenceIterator();
        ItemRuntimePlan predicateIterator = predicateAssignmentIterator.predicateIterator();

        // Is the left-hand-side of this predicate expression independent from input tuples?
        if (!isExpressionIndependentFromInputTuple(sequenceIterator, this.child)) {
            throw new JobWithinAJobException(
                    "A let clause expression cannot produce a big sequence of items for a big number of tuples, as this would lead to a data flow explosion. Rumble attempted to detect a join but the left-hand-side of the predicate expression in this let clause depends on the previous variables of the current FLWOR expression. You can try again by making sure that such is not the case.",
                    getMetadata());
        }

        List<ItemRuntimePlan> contextItemEqualityCriteria = new ArrayList<>();
        List<ItemRuntimePlan> inputTupleEqualityCriteria = new ArrayList<>();
        String failureMessage = extractEqualityComparisonsForConjunction(
                predicateIterator, contextItemEqualityCriteria, inputTupleEqualityCriteria);

        if (failureMessage != null) {
            throw new JobWithinAJobException(
                    "A let clause expression cannot produce a big sequence of items for a big number of tuples, as this would lead to a data flow explosion. "
                            + failureMessage,
                    getMetadata());
        }

        // Now we know we can execute the query as an equi-join.
        // First, we evaluate all input tuples.
        Dataset<Row> inputDF = childDF.getDataFrame();

        // We resolve the dependencies of the predicate expression.
        // If the predicate depends on position() or last(), we are not able yet to support this.
        Map<Name, VariableDependency> predicateDependencies = predicateIterator.getVariableDependencies();
        if (predicateDependencies.containsKey(Name.CONTEXT_POSITION)) {
            throw new UnsupportedFeatureException(
                    "Rumble detected an equi-join, but does not support yet position() in the join predicate.",
                    getMetadata());
        }
        if (predicateDependencies.containsKey(Name.CONTEXT_COUNT)) {
            throw new UnsupportedFeatureException(
                    "Rumble detected an equi-join, but does not support yet last() in the join predicate.",
                    getMetadata());
        }

        // Now we execute the left-hand-side of the predicate, which is the right side of the join.
        // We need to manually adjust the context item with the dependency mode the parent projection.
        Map<Name, VariableDependency> sequenceDependencies = new HashMap<>();
        sequenceDependencies.put(Name.CONTEXT_ITEM, DynamicContext.VariableDependency.FULL);
        Dataset<Row> expressionDF = ForClauseIterator.getDataFrameStartingClause(
                        sequenceIterator, Name.CONTEXT_ITEM, null, false, context, sequenceDependencies)
                .getDataFrame();

        // We compute the hashes for both sides of the equality predicate.
        ItemRuntimePlan contextItemValueExpression = getJoinKeyExpression(contextItemEqualityCriteria, getMetadata());
        expressionDF = LetClauseIterator.bindLetVariableInDataFrame(
                expressionDF,
                Name.createVariableInNoNamespace(SparkSessionManager.rightHandSideHashColumnName),
                this.sequenceType,
                contextItemValueExpression,
                context,
                Collections.singletonList(Name.CONTEXT_ITEM),
                null,
                true,
                getConfiguration());

        ItemRuntimePlan inputTupleValueExpression = getJoinKeyExpression(inputTupleEqualityCriteria, getMetadata());
        inputDF = LetClauseIterator.bindLetVariableInDataFrame(
                inputDF,
                Name.createVariableInNoNamespace(SparkSessionManager.leftHandSideHashColumnName),
                this.sequenceType,
                inputTupleValueExpression,
                context,
                (this.child == null || this.evaluationDepthLimit == 0)
                        ? Collections.emptyList()
                        : new ArrayList<Name>(this.child.getOutputTupleVariableNames()),
                null,
                true,
                getConfiguration());

        // We group the right-hand-side of the join by hash to prepare the left outer join.
        String hashedExpressionResults = FlworDataFrameUtils.createTempView(expressionDF);
        FlworDataFrameColumn variableNameAggregatedColumn =
                new FlworDataFrameColumn(this.variableName, FlworDataFrameColumn.ColumnFormat.NATIVE_SEQUENCE);
        boolean isBinary =
                FlworDataFrameUtils.isVariableAvailableAsSerializedSequence(expressionDF.schema(), Name.CONTEXT_ITEM);
        expressionDF = expressionDF
                .sparkSession()
                .sql(String.format(
                        "SELECT `%s`, collect_list(`%s`) AS %s FROM %s GROUP BY `%s`",
                        SparkSessionManager.rightHandSideHashColumnName,
                        Name.CONTEXT_ITEM.toString(),
                        variableNameAggregatedColumn,
                        hashedExpressionResults,
                        SparkSessionManager.rightHandSideHashColumnName));

        // We serialize back all grouped items as sequences of items.
        if (isBinary) {
            String groupedResults = FlworDataFrameUtils.createTempView(expressionDF);
            expressionDF
                    .sparkSession()
                    .udf()
                    .register("serializeArray", new GroupClauseSerializeAggregateResultsUDF(), DataTypes.BinaryType);
            FlworDataFrameColumn newVariableNameAggregatedColumn =
                    new FlworDataFrameColumn(this.variableName, FlworDataFrameColumn.ColumnFormat.SERIALIZED_SEQUENCE);

            expressionDF = expressionDF
                    .sparkSession()
                    .sql(String.format(
                            "SELECT `%s`, serializeArray(%s) AS %s FROM %s",
                            SparkSessionManager.rightHandSideHashColumnName,
                            variableNameAggregatedColumn,
                            newVariableNameAggregatedColumn,
                            groupedResults));
            variableNameAggregatedColumn = newVariableNameAggregatedColumn;
        }
        String groupedAndSerializedResults = FlworDataFrameUtils.createTempView(expressionDF);
        variableNameAggregatedColumn.setTableName(groupedAndSerializedResults);
        String inputTuples = FlworDataFrameUtils.createTempView(inputDF);

        // We gather the columns to select.
        // We need to project away the let clause variable because we re-create it.
        StructType inputSchema = inputDF.schema();
        List<Name> variableNamesToExclude = new ArrayList<>();
        variableNamesToExclude.add(this.variableName);
        Map<Name, VariableDependency> prefilterProjection = DynamicContext.copyVariableDependencies(parentProjection);
        DynamicContext.mergeVariableDependencies(prefilterProjection, predicateDependencies);
        prefilterProjection.put(this.variableName, prefilterProjection.get(Name.CONTEXT_ITEM));
        prefilterProjection.remove(Name.CONTEXT_ITEM);
        List<FlworDataFrameColumn> columnsToSelect =
                FlworDataFrameUtils.getColumns(inputSchema, prefilterProjection, null, variableNamesToExclude);
        String projectionVariables = FlworDataFrameUtils.getSQLColumnProjection(columnsToSelect, true);

        // Now we proceed with the left outer join.
        inputDF = inputDF.sparkSession()
                .sql(String.format(
                        "SELECT %s %s FROM %s LEFT OUTER JOIN %s ON `%s` = `%s`",
                        projectionVariables,
                        variableNameAggregatedColumn,
                        inputTuples,
                        groupedAndSerializedResults,
                        SparkSessionManager.rightHandSideHashColumnName,
                        SparkSessionManager.leftHandSideHashColumnName));

        // We now post-filter on the predicate, by hash group.
        RuntimeStaticContext staticContext = this.getStaticContext().toBuilder()
                .staticType(SequenceType.createSequenceType("item*"))
                .executionMode(ExecutionMode.LOCAL)
                .metadata(getMetadata())
                .build();

        ItemRuntimePlan filteringPredicateIterator = new PredicateIterator(
                new VariableReferenceIterator(this.variableName, staticContext), predicateIterator, staticContext);
        FLWORSchema outputSchema = childDF.getSchema();
        outputSchema.removeVariable(this.variableName);
        outputSchema = outputSchema.project(parentProjection, true);
        inputDF = LetClauseIterator.bindLetVariableInDataFrame(
                inputDF,
                this.variableName,
                this.sequenceType,
                filteringPredicateIterator,
                context,
                new ArrayList<Name>(this.getOutputTupleVariableNames()),
                parentProjection,
                false,
                getConfiguration(),
                outputSchema.getColumns());

        outputSchema.replaceVariable(
                this.variableName,
                this.sequenceType != null
                        ? this.sequenceType
                        : this.assignmentIterator.getRuntimeStaticContext().getStaticType(),
                FlworDataFrameUtils.getColumnBindings(this.variableName, inputDF.schema()));
        return new FlworDataFrame(inputDF, outputSchema);
    }

    private ItemRuntimePlan getJoinKeyExpression(List<ItemRuntimePlan> equalityCriteria, ExceptionMetadata metadata) {
        if (equalityCriteria.size() == 1) {
            return equalityCriteria.get(0);
        }

        RuntimeStaticContext staticContext = this.getStaticContext().toBuilder()
                .staticType(SequenceType.createSequenceType("item*"))
                .executionMode(ExecutionMode.LOCAL)
                .metadata(metadata)
                .build();

        return new ArrayRuntimeIterator(
                new CommaExpressionIterator(equalityCriteria, staticContext), staticContext, false);
    }

    private static String extractEqualityComparisonsForConjunction(
            ItemRuntimePlan predicateIterator,
            List<ItemRuntimePlan> contextItemEqualityCriteria,
            List<ItemRuntimePlan> inputTupleEqualityCriteria) {
        Stack<ItemRuntimePlan> candidateIterators = new Stack<>();
        candidateIterators.push(predicateIterator);
        while (!candidateIterators.isEmpty()) {
            ItemRuntimePlan iterator = candidateIterators.pop();
            if (iterator instanceof AndOperationIterator andIterator) {
                candidateIterators.push(andIterator.getLeftIterator());
                candidateIterators.push(andIterator.getRightIterator());
                continue;
            }
            if (!(iterator instanceof ComparisonIterator comparisonIterator)) {
                return "We did detect a predicate expression, but the criterion inside the predicate is not a comparison.";
            }
            if (!comparisonIterator.isValueEquality()) {
                return "We did detect a predicate expression, but the criterion inside the predicate is not a value equality comparison.";
            }

            ItemRuntimePlan leftHandSideOfJoinEqualityCriterion = comparisonIterator.getLeftIterator();
            ItemRuntimePlan rightHandSideOfJoinEqualityCriterion = comparisonIterator.getRightIterator();
            Set<Name> leftDependencies = new HashSet<>(leftHandSideOfJoinEqualityCriterion
                    .getVariableDependencies()
                    .keySet());
            Set<Name> rightDependencies = new HashSet<>(rightHandSideOfJoinEqualityCriterion
                    .getVariableDependencies()
                    .keySet());

            if (leftDependencies.size() == 1 && leftDependencies.contains(Name.CONTEXT_ITEM)) {
                if (!rightDependencies.contains(Name.CONTEXT_ITEM)) {
                    contextItemEqualityCriteria.add(leftHandSideOfJoinEqualityCriterion);
                    inputTupleEqualityCriteria.add(rightHandSideOfJoinEqualityCriterion);
                    continue;
                }
                return "We did detect a predicate expression, but the criterion inside the predicate is not comparing the left-hand-side of this predicate to the input tuple.";
            }

            if (rightDependencies.size() == 1 && rightDependencies.contains(Name.CONTEXT_ITEM)) {
                if (!leftDependencies.contains(Name.CONTEXT_ITEM)) {
                    contextItemEqualityCriteria.add(rightHandSideOfJoinEqualityCriterion);
                    inputTupleEqualityCriteria.add(leftHandSideOfJoinEqualityCriterion);
                    continue;
                }
                return "We did detect a predicate expression, but the criterion inside the predicate is not comparing the left-hand-side of this predicate to the input tuple.";
            }

            return "We did detect a predicate expression, but the criterion inside the predicate is not comparing the left-hand-side of this predicate to the input tuple.";
        }
        return null;
    }

    public static boolean isExpressionIndependentFromInputTuple(
            ItemRuntimePlan sequenceIterator, TupleRuntimePlan tupleIterator) {
        // Check that the expression does not depend functionally on the input tuples
        Set<Name> intersection =
                new HashSet<>(sequenceIterator.getVariableDependencies().keySet());
        intersection.retainAll(tupleIterator.getOutputTupleVariableNames());
        return intersection.isEmpty();
    }

    @Override
    public Map<Name, DynamicContext.VariableDependency> getDynamicContextVariableDependencies() {
        Map<Name, DynamicContext.VariableDependency> result =
                new TreeMap<>(this.assignmentIterator.getVariableDependencies());
        if (this.child != null && this.evaluationDepthLimit != 0) {
            for (Name var : this.child.getOutputTupleVariableNames()) {
                result.remove(var);
            }
            result.putAll(this.child.getDynamicContextVariableDependencies());
        }
        return result;
    }

    @Override
    public Set<Name> getOutputTupleVariableNames() {
        Set<Name> result = new HashSet<>();
        if (this.child != null && this.evaluationDepthLimit != 0) {
            result.addAll(this.child.getOutputTupleVariableNames());
        }
        result.add(this.variableName);
        return result;
    }

    @Override
    public void print(StringBuilder buffer, int indent) {
        super.print(buffer, indent);
        for (int i = 0; i < indent + 1; ++i) {
            buffer.append("  ");
        }
        buffer.append("Variable ").append(this.variableName).append("\n");
        this.assignmentIterator.print(buffer, indent + 1);
    }

    @Override
    public Map<Name, DynamicContext.VariableDependency> getInputTupleVariableDependencies(
            Map<Name, DynamicContext.VariableDependency> parentProjection) {
        if (this.child == null || this.evaluationDepthLimit == 0) {
            return Collections.emptyMap();
        }

        // start with an empty projection.

        // copy over the projection needed by the parent clause.
        Map<Name, DynamicContext.VariableDependency> projection = new TreeMap<>(parentProjection);

        // remove the variable that this clause binds.
        projection.remove(this.variableName);

        // add the variable dependencies needed by this for clause's expression.
        Map<Name, DynamicContext.VariableDependency> exprDependency = this.assignmentIterator.getVariableDependencies();
        for (Name variable : exprDependency.keySet()) {
            if (projection.containsKey(variable)) {
                if (projection.get(variable) != exprDependency.get(variable)) {
                    if (this.child != null
                            && this.evaluationDepthLimit != 0
                            && this.child.getOutputTupleVariableNames().contains(variable)) {
                        projection.put(variable, DynamicContext.VariableDependency.FULL);
                    }
                }
            } else {
                if (this.child != null
                        && this.evaluationDepthLimit != 0
                        && this.child.getOutputTupleVariableNames().contains(variable)) {
                    projection.put(variable, exprDependency.get(variable));
                }
            }
        }
        return projection;
    }

    /**
     * Extends a DataFrame with a new column obtained from the evaluation of an expression for each tuple.
     *
     * @param dataFrame the DataFrame to extend
     * @param newVariableName the name of the new column (variable)
     * @param sequenceType the sequence type of the new bound item, not used in case of hash
     * @param newVariableExpression the expression to evaluate
     * @param context the context (in addition to each tuple) in which to evaluation the expression
     * @param variablesInInputTuple the name of the variables that can be found in the input tuple (as opposed to those
     *        in the context)
     * @param outputTupleVariableDependencies the dependencies to project to (possibly null to keep everything).
     * @param hash whether or not to compute single-item hashes rather than the actual serialized sequences of items.
     * @return the DataFrame with the new column
     */
    public static Dataset<Row> bindLetVariableInDataFrame(
            Dataset<Row> dataFrame,
            Name newVariableName,
            SequenceType sequenceType,
            ItemRuntimePlan newVariableExpression,
            DynamicContext context,
            List<Name> variablesInInputTuple,
            Map<Name, DynamicContext.VariableDependency> outputTupleVariableDependencies,
            boolean hash,
            RumbleConfiguration conf) {
        return bindLetVariableInDataFrame(
                dataFrame,
                newVariableName,
                sequenceType,
                newVariableExpression,
                context,
                variablesInInputTuple,
                outputTupleVariableDependencies,
                hash,
                conf,
                null);
    }

    public static Dataset<Row> bindLetVariableInDataFrame(
            Dataset<Row> dataFrame,
            Name newVariableName,
            SequenceType sequenceType,
            ItemRuntimePlan newVariableExpression,
            DynamicContext context,
            List<Name> variablesInInputTuple,
            Map<Name, DynamicContext.VariableDependency> outputTupleVariableDependencies,
            boolean hash,
            RumbleConfiguration conf,
            List<FlworDataFrameColumn> selectedColumns) {
        return bindLetVariableInDataFrame(
                dataFrame,
                newVariableName,
                sequenceType,
                newVariableExpression,
                context,
                variablesInInputTuple,
                outputTupleVariableDependencies,
                hash,
                conf,
                selectedColumns,
                null);
    }

    private static Dataset<Row> bindLetVariableInDataFrame(
            Dataset<Row> dataFrame,
            Name newVariableName,
            SequenceType sequenceType,
            ItemRuntimePlan newVariableExpression,
            DynamicContext context,
            List<Name> variablesInInputTuple,
            Map<Name, DynamicContext.VariableDependency> outputTupleVariableDependencies,
            boolean hash,
            RumbleConfiguration conf,
            List<FlworDataFrameColumn> selectedColumns,
            FLWORSchema inputBindings) {
        StructType inputSchema = dataFrame.schema();
        // inputSchema.printTreeString();

        List<FlworDataFrameColumn> allColumns = selectedColumns != null
                ? selectedColumns
                : FlworDataFrameUtils.getColumns(
                        inputSchema, outputTupleVariableDependencies, null, Collections.singletonList(newVariableName));
        // for (String c : allColumns) {
        // System.out.println(c);
        // }

        // if we can (depending on the expression) use let natively without UDF

        if (!hash) {
            Dataset<Row> nativeQueryResult = null;
            if (conf.runtime().useNativeExecution()) {
                nativeQueryResult = tryNativeQuery(
                        dataFrame,
                        newVariableName,
                        newVariableExpression,
                        allColumns,
                        inputSchema,
                        context,
                        inputBindings);
            }

            if (nativeQueryResult != null) {
                return nativeQueryResult;
            }
        }

        // for (Name n : org.rumbledb.runtime.plan.newVariableExpression.getVariableDependencies().keySet()) {
        // System.out.println(n.toString() + " -> " +
        // org.rumbledb.runtime.plan.newVariableExpression.getVariableDependencies().get(n));
        // }
        //
        // for (Name n : variablesInInputTuple) {
        // System.out.println(n.toString() + " in input");
        // }

        // was not possible, we use let udf
        List<FlworDataFrameColumn> UDFcolumns = FlworDataFrameUtils.getColumns(
                inputSchema, newVariableExpression.getVariableDependencies(), variablesInInputTuple, null);
        // for (String c : UDFcolumns) {
        // System.out.println("UDF " + c);
        // }

        boolean isNative = false;
        if (!hash) {
            isNative = registerLetClauseUDF(
                    dataFrame, newVariableExpression, context, inputSchema, UDFcolumns, sequenceType);
        } else {
            dataFrame
                    .sparkSession()
                    .udf()
                    .register("hashUDF", new HashUDF(newVariableExpression, context, UDFcolumns), DataTypes.LongType);
        }

        String selectSQL = FlworDataFrameUtils.getSQLColumnProjection(allColumns, true);
        String UDFParameters = FlworDataFrameUtils.getUDFParametersFromColumns(UDFcolumns);

        String input = FlworDataFrameUtils.createTempView(dataFrame);

        FlworDataFrameColumn dfColumnSequence = new FlworDataFrameColumn(newVariableName, ColumnFormat.NATIVE_SEQUENCE);
        FlworDataFrameColumn dfColumnNative = new FlworDataFrameColumn(newVariableName, ColumnFormat.FULLY_NATIVE);

        if (!hash) {
            dataFrame = dataFrame
                    .sparkSession()
                    .sql(String.format(
                            "select %s letClauseUDF(%s) as %s from %s",
                            selectSQL, UDFParameters, isNative ? dfColumnNative : dfColumnSequence, input));

        } else {
            dataFrame = dataFrame
                    .sparkSession()
                    .sql(String.format(
                            "select %s hashUDF(%s) as %s from %s", selectSQL, UDFParameters, dfColumnNative, input));
        }
        return dataFrame;
    }

    public static boolean registerLetClauseUDF(
            Dataset<Row> dataFrame,
            ItemRuntimePlan newVariableExpression,
            DynamicContext context,
            StructType inputSchema,
            List<FlworDataFrameColumn> UDFcolumns,
            SequenceType sequenceType) {
        // for the moment we only consider native types with single arity (what about optional)
        if (sequenceType != null
                && !sequenceType.isEmptySequence()
                && sequenceType.getArity().equals(SequenceType.Arity.One)) {
            ItemType itemType = sequenceType.getItemType();

            if (itemType.equals(BuiltinTypesCatalogue.stringItem)) {
                dataFrame
                        .sparkSession()
                        .udf()
                        .register(
                                "letClauseUDF",
                                new GenericLetClauseUDF<String>(newVariableExpression, context, UDFcolumns, "String"),
                                DataTypes.StringType);
                return true;
            }

            if (itemType.equals(BuiltinTypesCatalogue.intItem)) {
                dataFrame
                        .sparkSession()
                        .udf()
                        .register(
                                "letClauseUDF",
                                new GenericLetClauseUDF<Integer>(newVariableExpression, context, UDFcolumns, "Integer"),
                                DataTypes.IntegerType);
                return true;
            }

            if (itemType.equals(BuiltinTypesCatalogue.integerItem)) {
                dataFrame
                        .sparkSession()
                        .udf()
                        .register(
                                "letClauseUDF",
                                new GenericLetClauseUDF<Integer>(
                                        newVariableExpression, context, UDFcolumns, "BigDecimal"),
                                TypeMappings.decimalType);
                return true;
            }

            if (itemType.equals(BuiltinTypesCatalogue.decimalItem)) {
                dataFrame
                        .sparkSession()
                        .udf()
                        .register(
                                "letClauseUDF",
                                new GenericLetClauseUDF<BigDecimal>(
                                        newVariableExpression, context, UDFcolumns, "BigDecimal"),
                                TypeMappings.decimalType);
                return true;
            }

            if (itemType.equals(BuiltinTypesCatalogue.doubleItem)) {
                dataFrame
                        .sparkSession()
                        .udf()
                        .register(
                                "letClauseUDF",
                                new GenericLetClauseUDF<Double>(newVariableExpression, context, UDFcolumns, "Double"),
                                DataTypes.DoubleType);
                return true;
            }
        }

        // if it is not one of the allowed sequence type we just return the default udf
        dataFrame
                .sparkSession()
                .udf()
                .register(
                        "letClauseUDF",
                        new ExpressionEvaluationUDF(newVariableExpression, context, UDFcolumns),
                        DataTypes.createArrayType(DataTypes.BinaryType));
        return false;
    }

    /**
     * Try to generate the native query for the let clause and run it, if successful return the resulting dataframe,
     * otherwise it returns null
     *
     * @param dataFrame input dataframe for the query
     * @param newVariableName name of the new bound variable
     * @param iterator let variable assignment expression iterator
     * @param allColumns other columns required in following clauses
     * @param inputSchema input schema of the dataframe
     * @param context current dynamic context of the dataframe
     * @return resulting dataframe of the let clause if successful, null otherwise
     */
    public static Dataset<Row> tryNativeQuery(
            Dataset<Row> dataFrame,
            Name newVariableName,
            ItemRuntimePlan iterator,
            List<FlworDataFrameColumn> allColumns,
            StructType inputSchema,
            DynamicContext context) {
        return tryNativeQuery(dataFrame, newVariableName, iterator, allColumns, inputSchema, context, null);
    }

    private static Dataset<Row> tryNativeQuery(
            Dataset<Row> dataFrame,
            Name newVariableName,
            ItemRuntimePlan iterator,
            List<FlworDataFrameColumn> allColumns,
            StructType inputSchema,
            DynamicContext context,
            FLWORSchema inputBindings) {
        String input = FlworDataFrameUtils.createTempView(dataFrame);
        NativeClauseContext letContext = inputBindings == null
                ? new NativeClauseContext(FLWOR_CLAUSES.LET, inputSchema, context)
                : new NativeClauseContext(FLWOR_CLAUSES.LET, dataFrame, context, inputBindings);
        letContext.setView(input);
        NativeClauseContext nativeQuery = NativeQueryRuntimePlan.generate(iterator, letContext);
        if (nativeQuery == NativeClauseContext.NoNativeQuery) {
            return null;
        }
        String selectSQL = FlworDataFrameUtils.getSQLColumnProjection(allColumns, true);
        log.info("Rumble was able to optimize a let clause to a native SQL query: "
                + String.format(
                        "select %s %s as `%s` from (%s)",
                        selectSQL,
                        nativeQuery.getResultingQuery(),
                        SequenceType.Arity.OneOrMore.isSubtypeOf(
                                        nativeQuery.getResultingType().getArity())
                                ? newVariableName + ".sequence"
                                : newVariableName,
                        nativeQuery.getView()));
        return dataFrame
                .sparkSession()
                .sql(String.format(
                        "select %s %s as `%s` from (%s)",
                        selectSQL,
                        nativeQuery.getResultingQuery(),
                        SequenceType.Arity.OneOrMore.isSubtypeOf(
                                        nativeQuery.getResultingType().getArity())
                                ? newVariableName + ".sequence"
                                : newVariableName,
                        nativeQuery.getView()));
    }

    @Override
    public boolean containsClause(FLWOR_CLAUSES kind) {
        if (kind == FLWOR_CLAUSES.LET) {
            return true;
        }
        if (this.child == null || this.evaluationDepthLimit == 0) {
            return false;
        }
        return this.child.containsClause(kind);
    }

    /**
     * Says whether this expression evaluation triggers a Spark job.
     *
     * @return true if the execution triggers a Spark, false otherwise, null if undetermined yet.
     */
    @Override
    public boolean isSparkJobNeeded() {
        if (this.child.isSparkJobNeeded()) {
            return true;
        }
        if (this.assignmentIterator.isSparkJobNeeded()) {
            return true;
        }
        switch (this.staticContext.getExecutionMode()) {
            case DATAFRAME:
                return true;
            case LOCAL:
                return false;
            case RDD:
                return true;
            case UNSET:
                return false;
            default:
                return false;
        }
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        if (this.child != null) {
            nativeClauseContext = NativeQueryRuntimePlan.generate(this.child, nativeClauseContext);
            if (nativeClauseContext == NativeClauseContext.NoNativeQuery) {
                return NativeClauseContext.NoNativeQuery;
            }
        } else if (nativeClauseContext.getView() == null) {
            return NativeClauseContext.NoNativeQuery;
        }
        nativeClauseContext.setClauseType(FLWOR_CLAUSES.LET);
        NativeClauseContext expressionContext =
                NativeQueryRuntimePlan.generate(this.assignmentIterator, nativeClauseContext);
        if (expressionContext == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        String variableName = nativeClauseContext.addVariable(this.variableName).toString();
        List<FlworDataFrameColumn> allColumns =
                FlworDataFrameUtils.getColumns((StructType) nativeClauseContext.getSchema(), null, null, null);
        if (SequenceType.Arity.OneOrMore.isSubtypeOf(
                expressionContext.getResultingType().getArity())) {
            variableName = variableName + ".sequence";
        }
        String resultString = String.format(
                "select %s %s as `%s` from (%s)",
                FlworDataFrameUtils.getSQLColumnProjection(allColumns, true),
                expressionContext.getResultingQuery(),
                variableName,
                expressionContext.getView());
        NativeClauseContext letClauseContext = new NativeClauseContext(nativeClauseContext);
        letClauseContext.setSchema(((StructType) letClauseContext.getSchema())
                .add(
                        variableName,
                        TypeMappings.getDataFrameDataTypeFromItemType(
                                expressionContext.getResultingType().getItemType(), this.getStaticContext())));
        letClauseContext.setView(resultString);
        letClauseContext.setResultingQuery(null);
        letClauseContext.setResultingType(null);
        return letClauseContext;
    }
}
