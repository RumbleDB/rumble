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
package org.rumbledb.runtime.flwor;

import java.nio.file.Path;
import java.util.*;

import org.apache.spark.api.java.JavaSparkContext;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.context.*;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.expressions.ExecutionMode;
import org.rumbledb.expressions.arithmetic.MultiplicativeExpression.MultiplicativeOperator;
import org.rumbledb.expressions.comparison.ComparisonExpression.ComparisonOperator;
import org.rumbledb.expressions.flowr.FLWOR_CLAUSES;
import org.rumbledb.expressions.flowr.OrderByClauseSortingKey;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.ConstantRuntimeIterator;
import org.rumbledb.runtime.TupleRuntimePlan;
import org.rumbledb.runtime.arithmetics.AdditiveOperationIterator;
import org.rumbledb.runtime.arithmetics.MultiplicativeOperationIterator;
import org.rumbledb.runtime.control.AtMostOneItemIfRuntimeIterator;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.flwor.clauses.*;
import org.rumbledb.runtime.flwor.expression.*;
import org.rumbledb.runtime.flwor.tuple.FlworTuple;
import org.rumbledb.runtime.functions.sequences.aggregate.CountFunctionIterator;
import org.rumbledb.runtime.functions.sequences.general.EmptyFunctionIterator;
import org.rumbledb.runtime.functions.sequences.general.ExistsFunctionIterator;
import org.rumbledb.runtime.functions.sequences.value.DistinctValuesFunctionIterator;
import org.rumbledb.runtime.misc.ComparisonIterator;
import org.rumbledb.runtime.plan.DataFrameRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.primary.AtMostOneItemVariableReferenceIterator;
import org.rumbledb.runtime.primary.IntegerRuntimeIterator;
import org.rumbledb.runtime.primary.VariableReferenceIterator;
import org.rumbledb.spark.SparkSessionManager;
import org.rumbledb.types.*;

class FlworSchemaPropagationTest {
    private static final Name X = Name.createVariableInNoNamespace("x");
    private static final Name N = Name.createVariableInNoNamespace("n");
    private static final Name Y = Name.createVariableInNoNamespace("y");
    private static SparkSession spark;

    @BeforeAll
    static void startSpark() {
        spark = SparkSessionManager.getInstance().getOrCreateSession();
    }

    private RuntimeStaticContext context(RumbleConfiguration config, ExecutionMode mode, String type) {
        return RuntimeStaticContext.builder()
                .configuration(config)
                .executionMode(mode)
                .metadata(ExceptionMetadata.EMPTY_METADATA)
                .staticType(SequenceType.createSequenceType(type))
                .build();
    }

    private FlworDataFrame input() {
        FLWORSchema schema = new FLWORSchema();
        schema.addColumn(
                X,
                new FLWORSchema.ColumnBinding(
                        "x",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.LongType));
        FlworDataFrame frame = new FlworDataFrame(spark.range(3).selectExpr("id AS x"), schema);
        // Spark sees a long, but the logical type is deliberately more precise.
        frame.setVariableType(X, SequenceType.createSequenceType("int"));
        return frame;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void countWhereOrderAndLetPreserveLogicalTypes(boolean nativeExecution) {
        RumbleConfiguration config = RumbleConfiguration.builder()
                .configureRuntime(r -> r.useNativeExecution(nativeExecution))
                .build();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        DynamicContext dynamic = new DynamicContext(config);
        FlworDataFrame source = input();
        TupleRuntimePlan plan = new Source(source, dfContext);
        plan = new CountClauseIterator(plan, N, dfContext);
        plan.setInputAndOutputTupleVariableDependencies(new HashMap<>(
                Map.of(X, DynamicContext.VariableDependency.FULL, N, DynamicContext.VariableDependency.FULL)));
        FLWORSchema countSchema = ((FlworDataFrame) plan.getDataFrame(dynamic)).getSchema();
        plan = new WhereClauseIterator(
                plan,
                new ConstantRuntimeIterator(
                        ItemFactory.getInstance().createBooleanItem(true),
                        context(config, ExecutionMode.LOCAL, "boolean")),
                dfContext);
        plan = new OrderByClauseIterator(
                plan,
                List.of(new OrderByClauseAnnotatedChildIterator(
                        new VariableReferenceIterator(X, context(config, ExecutionMode.LOCAL, "int")),
                        true,
                        CollationCatalogue.CODEPOINT_COLLATION,
                        OrderByClauseSortingKey.EMPTY_ORDER.LEAST)),
                false,
                dfContext);
        plan = new LetClauseIterator(
                plan,
                Y,
                SequenceType.createSequenceType("string"),
                new ConstantRuntimeIterator(
                        ItemFactory.getInstance().createStringItem("value"),
                        context(config, ExecutionMode.LOCAL, "string")),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(new HashMap<>(Map.of(
                X,
                DynamicContext.VariableDependency.FULL,
                N,
                DynamicContext.VariableDependency.FULL,
                Y,
                DynamicContext.VariableDependency.FULL)));
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(dynamic);
        assertEquals(SequenceType.createSequenceType("int"), result.getSchema().getVariableType(X));
        assertEquals(SequenceType.createSequenceType("long"), result.getSchema().getVariableType(N));
        assertEquals(
                SequenceType.createSequenceType("string"), result.getSchema().getVariableType(Y));
        assertEquals(countSchema.isBytes(N), result.getSchema().isBytes(N));
        assertEquals(countSchema.getNativeType(N), result.getSchema().getNativeType(N));
        assertTrue(result.isConsistent());
        assertEquals(3, result.getDataFrame().count());
        assertEquals(SequenceType.createSequenceType("int"), source.getVariableType(X));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void forPreservesInputTypesAndRecordsPosition(boolean nativeExecution) {
        RumbleConfiguration config = RumbleConfiguration.builder()
                .configureRuntime(r -> r.useNativeExecution(nativeExecution))
                .build();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        ForClauseIterator plan = new ForClauseIterator(
                new Source(input(), dfContext),
                Y,
                N,
                false,
                new ConstantRuntimeIterator(
                        ItemFactory.getInstance().createStringItem("value"),
                        context(config, ExecutionMode.LOCAL, "string")),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(new HashMap<>(Map.of(
                X,
                DynamicContext.VariableDependency.FULL,
                Y,
                DynamicContext.VariableDependency.FULL,
                N,
                DynamicContext.VariableDependency.FULL)));
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(new DynamicContext(config));
        assertEquals(SequenceType.createSequenceType("int"), result.getVariableType(X));
        assertEquals(SequenceType.createSequenceType("string"), result.getVariableType(Y));
        assertEquals(SequenceType.createSequenceType("long"), result.getVariableType(N));
        assertEquals(3, result.getDataFrame().count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groupingPreservesItemTypesAndWidensCollectedSequences(boolean nativeExecution) {
        RumbleConfiguration config = RumbleConfiguration.builder()
                .configureRuntime(r -> r.useNativeExecution(nativeExecution))
                .build();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        FLWORSchema schema = new FLWORSchema();
        schema.addColumn(
                X,
                new FLWORSchema.ColumnBinding(
                        "x",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.IntegerType));
        schema.addColumn(
                Y,
                new FLWORSchema.ColumnBinding(
                        "y",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.StringType));
        FlworDataFrame source =
                new FlworDataFrame(spark.sql("SELECT 1 AS x, 'a' AS y UNION ALL SELECT 1, 'b'"), schema);
        source.setVariableType(X, SequenceType.createSequenceType("int"));
        source.setVariableType(Y, SequenceType.createSequenceType("string"));
        GroupByClauseIterator plan = new GroupByClauseIterator(
                new Source(source, dfContext),
                List.of(new GroupByClauseSparkIteratorExpression(
                        null, X, CollationCatalogue.CODEPOINT_COLLATION, null)),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(new HashMap<>(
                Map.of(X, DynamicContext.VariableDependency.FULL, Y, DynamicContext.VariableDependency.FULL)));
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(new DynamicContext(config));
        assertEquals(SequenceType.createSequenceType("int"), result.getVariableType(X));
        assertEquals(SequenceType.createSequenceType("string*"), result.getVariableType(Y));
        assertEquals(1, result.getDataFrame().count());
    }

    @Test
    void nativeDistinctValuesHandlesBooleanSequencesAndEmptyBindings() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        RuntimeStaticContext context = context(config, ExecutionMode.LOCAL, "boolean*").toBuilder()
                .defaultCollation(CollationCatalogue.HTML_ASCII_CASE_INSENSITIVE_COLLATION)
                .build();
        DynamicContext dynamic = new DynamicContext(config);
        DistinctValuesFunctionIterator distinctValues =
                new DistinctValuesFunctionIterator(List.of(new VariableReferenceIterator(X, context)), context);
        var input = spark.range(0, 2, 1, 1).selectExpr("if(id = 0, array(true, false, true), null) AS `x.sequence`");
        var result = LetClauseIterator.tryNativeQuery(input, Y, distinctValues, List.of(), input.schema(), dynamic);
        assertNotNull(result);
        assertEquals(
                List.of(List.of(true, false), List.of()),
                result.collectAsList().stream()
                        .map(row -> row.<Boolean>getList(0))
                        .toList());

        var nullableElements = spark.sql("SELECT array(true, null) AS `x.sequence`");
        assertNull(LetClauseIterator.tryNativeQuery(
                nullableElements, Y, distinctValues, List.of(), nullableElements.schema(), dynamic));
    }

    @Test
    void nativeDistinctValuesChecksDefaultCollationOnlyForStrings() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        DynamicContext dynamic = new DynamicContext(config);
        RuntimeStaticContext numericContext = context(config, ExecutionMode.LOCAL, "integer*").toBuilder()
                .defaultCollation(CollationCatalogue.HTML_ASCII_CASE_INSENSITIVE_COLLATION)
                .build();
        VariableReferenceIterator numbers = new VariableReferenceIterator(X, numericContext);
        DistinctValuesFunctionIterator distinctNumbers =
                new DistinctValuesFunctionIterator(List.of(numbers), numericContext);
        var numericInput = spark.sql("SELECT array(1, 2, 1) AS `x.sequence`");
        var result = LetClauseIterator.tryNativeQuery(
                numericInput, Y, distinctNumbers, List.of(), numericInput.schema(), dynamic);
        assertNotNull(result);
        assertEquals(List.of(1, 2), result.first().getList(0));

        var explicitCollation = new ConstantRuntimeIterator(
                ItemFactory.getInstance().createStringItem("urn:unsupported-collation"),
                context(config, ExecutionMode.LOCAL, "string"));
        var explicitDistinct = new DistinctValuesFunctionIterator(List.of(numbers, explicitCollation), numericContext);
        assertNull(LetClauseIterator.tryNativeQuery(
                numericInput, Y, explicitDistinct, List.of(), numericInput.schema(), dynamic));

        RuntimeStaticContext stringContext = numericContext.toBuilder()
                .staticType(SequenceType.createSequenceType("string*"))
                .build();
        var distinctStrings = new DistinctValuesFunctionIterator(
                List.of(new VariableReferenceIterator(X, stringContext)), stringContext);
        var stringInput = spark.sql("SELECT array('a', 'A') AS `x.sequence`");
        assertNull(LetClauseIterator.tryNativeQuery(
                stringInput, Y, distinctStrings, List.of(), stringInput.schema(), dynamic));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void joinsCarryBothInputsAndMakeOuterBindingsOptional(boolean leftOuter) {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        FLWORSchema schema = new FLWORSchema();
        schema.addColumn(
                Y,
                new FLWORSchema.ColumnBinding(
                        "stored_y",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.StringType));
        FlworDataFrame right = new FlworDataFrame(spark.sql("SELECT 'value' AS stored_y"), schema);
        right.setVariableType(Y, SequenceType.createSequenceType("string"));
        Name flag = Name.createVariableInNoNamespace("flag");
        FlworDataFrame left = input();
        FLWORSchema withFlag = left.getSchema();
        withFlag.replaceVariable(
                X,
                SequenceType.createSequenceType("int"),
                List.of(new FLWORSchema.ColumnBinding(
                        "stored_x",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.LongType)));
        withFlag.replaceVariable(
                flag,
                SequenceType.createSequenceType("boolean"),
                List.of(new FLWORSchema.ColumnBinding(
                        "flag",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.BooleanType)));
        left = new FlworDataFrame(left.getDataFrame().selectExpr("x AS stored_x", "true AS flag"), withFlag);
        FlworDataFrame result = JoinClauseIterator.joinInputTupleWithSequenceOnPredicate(
                new DynamicContext(config),
                left,
                right,
                Map.of(X, DynamicContext.VariableDependency.FULL, Y, DynamicContext.VariableDependency.FULL),
                List.of(X, flag),
                List.of(Y),
                new VariableReferenceIterator(flag, context(config, ExecutionMode.LOCAL, "boolean")),
                leftOuter,
                null,
                ExceptionMetadata.EMPTY_METADATA,
                dfContext);
        assertEquals(SequenceType.createSequenceType("int"), result.getVariableType(X));
        assertEquals(SequenceType.createSequenceType(leftOuter ? "string?" : "string"), result.getVariableType(Y));
        assertEquals(3, result.getDataFrame().count());
    }

    @Test
    void nativeWherePreservesLogicalMetadata() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        Name flag = Name.createVariableInNoNamespace("flag");
        FlworDataFrame source = input();
        FLWORSchema withFlag = source.getSchema();
        withFlag.replaceVariable(
                flag,
                SequenceType.createSequenceType("boolean"),
                List.of(new FLWORSchema.ColumnBinding(
                        "flag",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.BooleanType)));
        source = new FlworDataFrame(source.getDataFrame().selectExpr("*", "true AS flag"), withFlag);
        FlworDataFrame result = WhereClauseIterator.tryNativeQuery(
                source,
                new VariableReferenceIterator(flag, context(config, ExecutionMode.LOCAL, "boolean")),
                new DynamicContext(config),
                ExceptionMetadata.EMPTY_METADATA);
        assertNotNull(result, "The test must exercise native SQL, not a fallback");
        assertEquals(SequenceType.createSequenceType("int"), result.getVariableType(X));
        assertEquals(3, result.getDataFrame().count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeComparisonUsesInputBindingsForBothOperands(boolean capturedRightOperand) {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        RuntimeStaticContext floatContext = context(config, ExecutionMode.LOCAL, "float");
        DynamicContext outer = new DynamicContext(config);
        var rows = spark.range(3).selectExpr("CAST(id AS FLOAT) AS x", "CAST(1 AS FLOAT) AS y");
        if (capturedRightOperand) {
            outer.getVariableValues()
                    .addVariableValue(Y, List.of(ItemFactory.getInstance().createFloatItem(1f)));
            rows = rows.select("x");
        }
        FLWORSchema bindings = new FLWORSchema();
        bindings.replaceVariable(
                X, floatContext.getStaticType(), FlworDataFrameUtils.getColumnBindings(X, rows.schema()));
        if (!capturedRightOperand) {
            bindings.replaceVariable(
                    Y, floatContext.getStaticType(), FlworDataFrameUtils.getColumnBindings(Y, rows.schema()));
        }

        var comparison = new ComparisonIterator(
                new AtMostOneItemVariableReferenceIterator(X, floatContext),
                new AtMostOneItemVariableReferenceIterator(Y, floatContext),
                ComparisonOperator.VC_LT,
                context(config, ExecutionMode.LOCAL, "boolean"));
        var result = WhereClauseIterator.tryNativeQuery(
                new FlworDataFrame(rows, bindings),
                comparison,
                new DynamicContext(outer),
                ExceptionMetadata.EMPTY_METADATA);
        assertNotNull(result);
        assertEquals(
                List.of(0f),
                result.getDataFrame().select("x").collectAsList().stream()
                        .map(row -> row.getFloat(0))
                        .toList());
    }

    @Test
    void nativeIfBranchesUseTheInputRowSchema() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var inputSchema = new StructType()
                .add("n", DataTypes.BooleanType)
                .add("x", DataTypes.FloatType)
                .add("y", DataTypes.FloatType);
        var condition = new AtMostOneItemVariableReferenceIterator(N, context(config, ExecutionMode.LOCAL, "boolean"));
        RuntimeStaticContext floatContext = context(config, ExecutionMode.LOCAL, "float");
        var conditional = new AtMostOneItemIfRuntimeIterator(
                condition,
                new AtMostOneItemVariableReferenceIterator(X, floatContext),
                new AtMostOneItemVariableReferenceIterator(Y, floatContext),
                floatContext);
        var nativeContext = new NativeClauseContext(FLWOR_CLAUSES.LET, inputSchema, new DynamicContext(config));

        var conditionResult = NativeQueryRuntimePlan.generate(condition, nativeContext);
        assertEquals(inputSchema, conditionResult.getInputSchema());
        assertEquals(DataTypes.BooleanType, conditionResult.getOutputSchema());
        var result = NativeQueryRuntimePlan.generate(conditional, nativeContext);
        assertNotSame(NativeClauseContext.NoNativeQuery, result);
        assertEquals(inputSchema, result.getInputSchema());

        var rows = spark.sql(
                "SELECT true AS n, CAST(3 AS FLOAT) AS x, CAST(5 AS FLOAT) AS y UNION ALL SELECT false, CAST(3 AS FLOAT), CAST(5 AS FLOAT)");
        assertEquals(
                List.of(3f, 5f),
                rows.selectExpr(result.getResultingQuery()).collectAsList().stream()
                        .map(row -> row.getFloat(0))
                        .toList());
    }

    @Test
    void nativeLocalReferenceDeclinesUnsupportedBindings() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var parent = new DynamicContext(config);
        var value = ItemFactory.getInstance().createFloatItem(1f);
        parent.getVariableValues().addVariableValue(Y, List.of(value));
        var child = new DynamicContext(parent);
        var nativeContext = new NativeClauseContext(FLWOR_CLAUSES.LET, new StructType(), child);
        var reference = new AtMostOneItemVariableReferenceIterator(Y, context(config, ExecutionMode.LOCAL, "float?"));

        child.getVariableValues().addVariableValue(Y, List.of());
        assertSame(NativeClauseContext.NoNativeQuery, reference.generateNativeQuery(nativeContext));
        child.getVariableValues().addVariableValue(Y, List.of(value, value));
        assertSame(NativeClauseContext.NoNativeQuery, reference.generateNativeQuery(nativeContext));
        child.getVariableValues()
                .addVariableValue(Y, List.of(ItemFactory.getInstance().createFloatItem(Float.NaN)));
        assertSame(NativeClauseContext.NoNativeQuery, reference.generateNativeQuery(nativeContext));
        child.getVariableValues().removeVariable(Y);
        var distributed =
                JavaSparkContext.fromSparkContext(spark.sparkContext()).parallelize(List.of(value));
        child.getVariableValues().addVariableValue(Y, distributed);
        assertSame(NativeClauseContext.NoNativeQuery, reference.generateNativeQuery(nativeContext));
    }

    @Test
    void nativeLetUsesStaticFloatSingletonFromFilteredParquetColumn(@TempDir Path directory) {
        RumbleConfiguration config = RumbleConfiguration.builder()
                .configureRuntime(r -> r.useNativeExecution(true))
                .build();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        RuntimeStaticContext floatContext = context(config, ExecutionMode.LOCAL, "float");
        DynamicContext dynamic = new DynamicContext(config);
        String parquet = directory.resolve("values.parquet").toUri().toString();
        spark.sql("SELECT CAST(42 AS FLOAT) AS x UNION ALL SELECT CAST(NULL AS FLOAT)")
                .write()
                .parquet(parquet);
        var filtered = spark.read().parquet(parquet).where("x IS NOT NULL");
        assertTrue(filtered.schema().apply("x").nullable());
        FLWORSchema bindings = new FLWORSchema();
        var column =
                new FLWORSchema.ColumnBinding("x", FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE, DataTypes.FloatType);
        bindings.replaceVariable(X, SequenceType.createSequenceType("float"), List.of(column));

        var reference = new AtMostOneItemVariableReferenceIterator(X, floatContext);
        var plan = new LetClauseIterator(
                new Source(new FlworDataFrame(filtered, bindings), dfContext),
                Y,
                null,
                new AdditiveOperationIterator(
                        reference,
                        new IntegerRuntimeIterator("1", context(config, ExecutionMode.LOCAL, "integer")),
                        false,
                        floatContext),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(
                new HashMap<>(Map.of(Y, DynamicContext.VariableDependency.FULL)));
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(dynamic);
        assertEquals(
                DataTypes.FloatType, result.getDataFrame().schema().apply("y").dataType());
        assertEquals(
                List.of(43f),
                result.getDataFrame().collectAsList().stream()
                        .map(row -> row.getFloat(0))
                        .toList());
    }

    @ParameterizedTest
    @CsvSource({
        "LET, double, double, One",
        "LET, string, string, One",
        "LET, boolean, boolean, One",
        "LET, integer, int, One",
        "WHERE, boolean, boolean, One",
        "RETURN, float, float, One",
        "RETURN, float?, float, OneOrZero",
        "RETURN, object, struct<n:float>, One",
        "RETURN, object?, struct<n:float>, OneOrZero",
        "RETURN, item, binary,"
    })
    void nativeReferencesUseStaticCardinality(
            FLWOR_CLAUSES clause, String staticType, String sparkType, SequenceType.Arity expectedArity) {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var schema = new StructType().add("x", sparkType);
        var reference = new AtMostOneItemVariableReferenceIterator(X, context(config, ExecutionMode.LOCAL, staticType));
        var result = reference.generateNativeQuery(new NativeClauseContext(clause, schema, new DynamicContext(config)));
        if (expectedArity == null) {
            assertSame(NativeClauseContext.NoNativeQuery, result);
        } else {
            assertEquals(expectedArity, result.getResultingType().getArity());
        }
    }

    @Test
    void nativeSingletonReferenceUsesLogicalColumnTypeAndStaticArity() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var objectColumnType = new StructType().add("n", DataTypes.FloatType);
        var sparkSchema = new StructType().add("x", objectColumnType);
        FLWORSchema bindings = new FLWORSchema();
        bindings.replaceVariable(
                X,
                SequenceType.createSequenceType("object"),
                List.of(new FLWORSchema.ColumnBinding(
                        "x", FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE, objectColumnType)));
        var context = new NativeClauseContext(FLWOR_CLAUSES.RETURN, sparkSchema, new DynamicContext(config), bindings);
        var reference = new AtMostOneItemVariableReferenceIterator(X, context(config, ExecutionMode.LOCAL, "object?"));

        var result = reference.generateNativeQuery(new NativeClauseContext(context));
        assertEquals(SequenceType.createSequenceType("object?"), result.getResultingType());
        assertEquals(objectColumnType, result.getOutputSchema());
        assertEquals(sparkSchema, result.getInputSchema());

        var physicalOnly = new NativeClauseContext(FLWOR_CLAUSES.RETURN, sparkSchema, new DynamicContext(config));
        assertNotEquals(
                result.getResultingType(),
                reference.generateNativeQuery(physicalOnly).getResultingType());
    }

    @Test
    void nativePositionComparisonUsesIntegerColumns() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var integerContext = context(config, ExecutionMode.LOCAL, "integer");
        var rows = spark.sql("SELECT 1 AS pos1, 2 AS pos2 UNION ALL SELECT 2, 1");
        var bindings = new FLWORSchema();
        bindings.replaceVariable(
                X,
                integerContext.getStaticType(),
                List.of(new FLWORSchema.ColumnBinding(
                        "pos1", FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE, DataTypes.IntegerType)));
        bindings.replaceVariable(
                Y,
                integerContext.getStaticType(),
                List.of(new FLWORSchema.ColumnBinding(
                        "pos2", FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE, DataTypes.IntegerType)));
        var left = new AtMostOneItemVariableReferenceIterator(X, integerContext);
        var right = new AtMostOneItemVariableReferenceIterator(Y, integerContext);
        var dynamic = new DynamicContext(config);
        var comparison = new ComparisonIterator(
                left, right, ComparisonOperator.VC_LT, context(config, ExecutionMode.LOCAL, "boolean"));
        var result = WhereClauseIterator.tryNativeQuery(
                new FlworDataFrame(rows, bindings), comparison, dynamic, ExceptionMetadata.EMPTY_METADATA);
        assertNotNull(result);
        assertEquals(1, result.getDataFrame().count());
        assertEquals(1, result.getDataFrame().first().getInt(0));

        var addition = new AdditiveOperationIterator(left, right, false, integerContext);
        var nativeContext = new NativeClauseContext(FLWOR_CLAUSES.LET, rows.schema(), dynamic, bindings);
        assertSame(NativeClauseContext.NoNativeQuery, addition.generateNativeQuery(nativeContext));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeOptionalReferenceReturnsEmptyForMissingValue(boolean sequenceStorage) {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var staticContext = context(config, ExecutionMode.LOCAL, "integer?");
        var rows = spark.sql(
                sequenceStorage
                        ? "SELECT array(7) AS payload UNION ALL SELECT array()"
                        : "SELECT 7 AS payload UNION ALL SELECT NULL");
        var bindings = new FLWORSchema();
        bindings.replaceVariable(
                X,
                staticContext.getStaticType(),
                List.of(new FLWORSchema.ColumnBinding(
                        "payload",
                        sequenceStorage
                                ? FlworDataFrameColumn.ColumnFormat.NATIVE_SEQUENCE
                                : FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        rows.schema().apply("payload").dataType())));
        var dynamic = new DynamicContext(config);
        var reference = new AtMostOneItemVariableReferenceIterator(X, staticContext);
        var nativeContext = new NativeClauseContext(FLWOR_CLAUSES.RETURN, rows.schema(), dynamic, bindings);
        var translation = reference.generateNativeQuery(nativeContext);
        assertEquals(staticContext.getStaticType(), translation.getResultingType());
        assertEquals(DataTypes.IntegerType, translation.getOutputSchema());
        assertEquals(rows.schema(), translation.getInputSchema());
        var result = ReturnClauseIterator.tryNativeQuery(rows, reference, rows.schema(), bindings, dynamic);
        assertNotNull(result);
        assertEquals(1, result.count());
        assertEquals(7, result.first().getInt(0));
    }

    @ParameterizedTest
    @CsvSource({"mul, 6", "add, 5", "sub, -1", "div, 0.6666667"})
    void nativeArithmeticPropagatesMissingOptionalOperands(String operator, float expected) {
        var config = RumbleConfiguration.defaultConfiguration();
        var operand = context(config, ExecutionMode.LOCAL, "float?");
        var rows = spark.sql("SELECT CAST(x AS FLOAT) AS x, CAST(y AS FLOAT) AS y FROM VALUES "
                + "(2, 3), (NULL, 3), (2, NULL), (NULL, NULL) AS operands(x, y)");
        var bindings = new FLWORSchema();
        bindings.replaceVariable(X, operand.getStaticType(), FlworDataFrameUtils.getColumnBindings(X, rows.schema()));
        bindings.replaceVariable(Y, operand.getStaticType(), FlworDataFrameUtils.getColumnBindings(Y, rows.schema()));
        var dynamic = new DynamicContext(config);
        var nativeContext = new NativeClauseContext(FLWOR_CLAUSES.RETURN, rows.schema(), dynamic, bindings);
        var left = new AtMostOneItemVariableReferenceIterator(X, operand);
        var right = new AtMostOneItemVariableReferenceIterator(Y, operand);
        var arithmetic =
                switch (operator) {
                    case "mul" -> new MultiplicativeOperationIterator(left, right, MultiplicativeOperator.MUL, operand);
                    case "div" -> new MultiplicativeOperationIterator(left, right, MultiplicativeOperator.DIV, operand);
                    default -> new AdditiveOperationIterator(left, right, operator.equals("sub"), operand);
                };

        var translation = arithmetic.generateNativeQuery(nativeContext);
        assertEquals(operand.getStaticType(), translation.getResultingType());
        var sqlRows = rows.selectExpr(translation.getResultingQuery()).collectAsList();
        assertEquals(3, sqlRows.stream().filter(row -> row.isNullAt(0)).count());
        assertEquals(
                List.of(expected),
                sqlRows.stream()
                        .filter(row -> !row.isNullAt(0))
                        .map(row -> row.getFloat(0))
                        .toList());

        var result = ReturnClauseIterator.tryNativeQuery(rows, arithmetic, rows.schema(), bindings, dynamic);
        assertNotNull(result);
        assertEquals(1, result.count());
        assertEquals(expected, result.first().getFloat(0));
    }

    @Test
    void nativeCorrelatedReturnExposesTheOptionalArithmeticColumn() {
        var config = RumbleConfiguration.defaultConfiguration();
        var operand = context(config, ExecutionMode.LOCAL, "float?");
        var rows = spark.sql("SELECT CAST(6 AS FLOAT) AS x UNION ALL SELECT CAST(NULL AS FLOAT)");
        var bindings = new FLWORSchema();
        bindings.replaceVariable(X, operand.getStaticType(), FlworDataFrameUtils.getColumnBindings(X, rows.schema()));
        var scope = new NativeClauseContext(FLWOR_CLAUSES.LET, rows.schema(), new DynamicContext(config), bindings);
        scope.setView(FlworDataFrameUtils.createTempView(rows));

        var difference = new AdditiveOperationIterator(
                new AtMostOneItemVariableReferenceIterator(X, operand),
                new IntegerRuntimeIterator("1", context(config, ExecutionMode.LOCAL, "integer")),
                true,
                operand);
        var nestedLet = new LetClauseIterator(null, Y, operand.getStaticType(), difference, operand);
        var nestedReturn =
                new ReturnClauseIterator(nestedLet, new AtMostOneItemVariableReferenceIterator(Y, operand), operand);
        var translation = nestedReturn.generateNativeQuery(scope);
        assertEquals(operand.getStaticType(), translation.getResultingType());
        assertEquals(DataTypes.FloatType, translation.getOutputSchema());

        var result = spark.sql("SELECT " + translation.getResultingQuery() + " FROM (" + translation.getView() + ")")
                .collectAsList();
        assertEquals(1, result.stream().filter(row -> row.isNullAt(0)).count());
        assertEquals(
                List.of(5f),
                result.stream()
                        .filter(row -> !row.isNullAt(0))
                        .map(row -> row.getFloat(0))
                        .toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"float", "double"})
    void nativeFloatingPointDivisionPreservesZeroDivisorSemantics(String type) {
        var config = RumbleConfiguration.defaultConfiguration();
        var operand = context(config, ExecutionMode.LOCAL, type + "?");
        var rows = spark.sql(("SELECT id, CAST(x AS %1$s) AS x, CAST(y AS %1$s) AS y FROM VALUES "
                        + "(0, '6', '0.0'), (1, '6', '-0.0'), (2, '-6', '-0.0'), (3, '0.0', '0.0'), "
                        + "(4, 'NaN', '0.0'), (5, NULL, '0.0'), (6, '0.0', '-2') AS operands(id, x, y)")
                .formatted(type));
        var bindings = new FLWORSchema();
        bindings.replaceVariable(X, operand.getStaticType(), FlworDataFrameUtils.getColumnBindings(X, rows.schema()));
        bindings.replaceVariable(Y, operand.getStaticType(), FlworDataFrameUtils.getColumnBindings(Y, rows.schema()));
        var nativeContext =
                new NativeClauseContext(FLWOR_CLAUSES.RETURN, rows.schema(), new DynamicContext(config), bindings);
        var division = new MultiplicativeOperationIterator(
                new AtMostOneItemVariableReferenceIterator(X, operand),
                new AtMostOneItemVariableReferenceIterator(Y, operand),
                MultiplicativeOperator.DIV,
                operand);

        var translation = division.generateNativeQuery(nativeContext);
        var result = rows.selectExpr("id", translation.getResultingQuery() + " AS quotient");
        assertEquals(type, result.schema().apply("quotient").dataType().typeName());
        var values = result.orderBy("id").collectAsList().stream()
                .map(row -> row.isNullAt(1) ? null : ((Number) row.get(1)).doubleValue())
                .toList();
        assertEquals(
                Arrays.asList(
                        Double.POSITIVE_INFINITY,
                        Double.NEGATIVE_INFINITY,
                        Double.POSITIVE_INFINITY,
                        Double.NaN,
                        Double.NaN,
                        null,
                        -0.0d),
                values);
    }

    @Test
    void nativeSequenceAndArrayItemUseDifferentCardinalities() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var rows = spark.sql("SELECT array(3, 5) AS payload");
        var arrayType = rows.schema().apply("payload").dataType();
        var dynamic = new DynamicContext(config);
        var bindings = new FLWORSchema();
        var sequenceContext = context(config, ExecutionMode.LOCAL, "long+");
        bindings.replaceVariable(
                X,
                sequenceContext.getStaticType(),
                List.of(new FLWORSchema.ColumnBinding(
                        "payload", FlworDataFrameColumn.ColumnFormat.NATIVE_SEQUENCE, arrayType)));
        var sequenceReference = new VariableReferenceIterator(X, sequenceContext);
        var sequence = sequenceReference.generateNativeQuery(
                new NativeClauseContext(FLWOR_CLAUSES.RETURN, rows.schema(), dynamic, bindings));
        assertEquals(sequenceContext.getStaticType(), sequence.getResultingType());
        assertEquals(arrayType, sequence.getOutputSchema());
        var result = ReturnClauseIterator.tryNativeQuery(rows, sequenceReference, rows.schema(), bindings, dynamic);
        assertNotNull(result);
        assertEquals(
                List.of(3, 5),
                result.collectAsList().stream().map(row -> row.getInt(0)).toList());

        var arrayContext = context(config, ExecutionMode.LOCAL, "array");
        bindings.replaceVariable(
                X,
                arrayContext.getStaticType(),
                List.of(new FLWORSchema.ColumnBinding(
                        "payload", FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE, arrayType)));
        var arrayReference = new AtMostOneItemVariableReferenceIterator(X, arrayContext);
        var array = arrayReference.generateNativeQuery(
                new NativeClauseContext(FLWOR_CLAUSES.RETURN, rows.schema(), dynamic, bindings));
        assertEquals(arrayContext.getStaticType(), array.getResultingType());
        assertEquals(arrayType, array.getOutputSchema());
        var arrayResult = ReturnClauseIterator.tryNativeQuery(rows, arrayReference, rows.schema(), bindings, dynamic);
        assertNotNull(arrayResult);
        assertEquals(List.of(3, 5), arrayResult.first().getList(0));

        var booleanContext = context(config, ExecutionMode.LOCAL, "boolean");
        var exists = new ExistsFunctionIterator(List.of(arrayReference), booleanContext);
        var empty = new EmptyFunctionIterator(List.of(arrayReference), booleanContext);
        var arrayScope = new NativeClauseContext(FLWOR_CLAUSES.RETURN, rows.schema(), dynamic, bindings);
        var emptyArrayItem = rows.selectExpr("CAST(array() AS ARRAY<INT>) AS payload");
        assertTrue(emptyArrayItem
                .selectExpr(exists.generateNativeQuery(arrayScope).getResultingQuery())
                .first()
                .getBoolean(0));
        assertFalse(emptyArrayItem
                .selectExpr(empty.generateNativeQuery(arrayScope).getResultingQuery())
                .first()
                .getBoolean(0));
    }

    @ParameterizedTest
    @CsvSource({
        "SERIALIZED_SEQUENCE, binary",
        "NATIVE_SEQUENCE, array<binary>",
        "COUNT, bigint",
        "SUM, bigint",
        "MIN, bigint",
        "MAX, bigint",
        "AVERAGE, double"
    })
    void variableReferenceDeclinesNonValueBindings(FlworDataFrameColumn.ColumnFormat format, String sparkType) {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        var schema = new StructType().add("payload", sparkType);
        var bindings = new FLWORSchema();
        bindings.addColumn(
                X,
                new FLWORSchema.ColumnBinding(
                        "payload", format, schema.apply("payload").dataType()));
        var nativeContext = new NativeClauseContext(FLWOR_CLAUSES.RETURN, schema, new DynamicContext(config), bindings);
        var reference = new VariableReferenceIterator(X, context(config, ExecutionMode.LOCAL, "item*"));
        assertSame(NativeClauseContext.NoNativeQuery, reference.generateNativeQuery(nativeContext));
        if (format == FlworDataFrameColumn.ColumnFormat.COUNT) {
            var count = new CountFunctionIterator(List.of(reference), context(config, ExecutionMode.LOCAL, "integer"));
            var countResult = count.generateNativeQuery(nativeContext);
            assertEquals("`payload`", countResult.getResultingQuery());
            assertEquals(DataTypes.LongType, countResult.getOutputSchema());
        }
    }

    @Test
    void letRebindingReplacesThePreviousLogicalType() {
        RumbleConfiguration config = RumbleConfiguration.defaultConfiguration();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        FlworDataFrame source = input();
        LetClauseIterator plan = new LetClauseIterator(
                new Source(source, dfContext),
                X,
                SequenceType.createSequenceType("string"),
                new ConstantRuntimeIterator(
                        ItemFactory.getInstance().createStringItem("replacement"),
                        context(config, ExecutionMode.LOCAL, "string")),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(
                new HashMap<>(Map.of(X, DynamicContext.VariableDependency.FULL)));
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(new DynamicContext(config));
        assertEquals(
                SequenceType.createSequenceType("string"), result.getSchema().getVariableType(X));
        assertEquals(SequenceType.createSequenceType("int"), source.getVariableType(X));
        assertEquals(3, result.getDataFrame().count());
    }

    @Test
    void projectionRebindingAndSnapshotsDoNotLeakTypes() {
        FlworDataFrame source = input();
        FLWORSchema snapshot = source.getSchema();
        snapshot.setVariableType(X, SequenceType.createSequenceType("string"));
        assertEquals(SequenceType.createSequenceType("int"), source.getVariableType(X));
        FlworDataFrame filtered = source.sql("SELECT * FROM " + source.createTempView() + " WHERE x > 0");
        assertEquals(SequenceType.createSequenceType("int"), filtered.getVariableType(X));
        FLWORSchema replacement = source.getSchema();
        replacement.replaceVariable(
                X,
                SequenceType.createSequenceType("string"),
                List.of(new FLWORSchema.ColumnBinding(
                        "x",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.StringType)));
        FlworDataFrame rebound = new FlworDataFrame(spark.sql("SELECT 'replacement' AS x"), replacement);
        assertEquals(SequenceType.createSequenceType("string"), rebound.getVariableType(X));
        assertEquals(SequenceType.createSequenceType("int"), source.getVariableType(X));
        assertThrows(
                org.rumbledb.exceptions.OurBadException.class,
                () -> new FlworDataFrame(spark.sql("SELECT 'replacement' AS x"), source.getSchema()));
        assertThrows(
                org.rumbledb.exceptions.OurBadException.class,
                () -> new FlworDataFrame(
                        source.getDataFrame().selectExpr("x AS y"),
                        source.getSchema().selectVariables(List.of())));
    }

    @Test
    void explicitBindingsDriveColumnsDependenciesAndProjection() {
        FLWORSchema schema = new FLWORSchema();
        schema.addColumn(
                X,
                new FLWORSchema.ColumnBinding(
                        "value_column",
                        FlworDataFrameColumn.ColumnFormat.FULLY_NATIVE,
                        org.apache.spark.sql.types.DataTypes.IntegerType));
        schema.addColumn(
                X,
                new FLWORSchema.ColumnBinding(
                        "count_column",
                        FlworDataFrameColumn.ColumnFormat.COUNT,
                        org.apache.spark.sql.types.DataTypes.LongType));
        schema.setVariableType(X, SequenceType.createSequenceType("int"));
        FlworDataFrame frame =
                new FlworDataFrame(spark.sql("SELECT 7 AS value_column, CAST(1 AS BIGINT) AS count_column"), schema);
        assertEquals(List.of(X), frame.getVariableNames());
        assertEquals(
                "value_column",
                frame.getColumns(Map.of(X, DynamicContext.VariableDependency.FULL), null, null)
                        .get(0)
                        .getColumnName());
        assertEquals(
                "count_column",
                frame.getColumns(Map.of(X, DynamicContext.VariableDependency.COUNT), null, null)
                        .get(0)
                        .getColumnName());
        assertTrue(frame.getColumns(null, null, List.of(X)).isEmpty());
        FlworDataFrame projected = new FlworDataFrame(
                frame.getDataFrame().select("value_column"),
                frame.getSchema().project(Map.of(X, DynamicContext.VariableDependency.FULL), false));
        assertEquals(List.of(X), projected.getVariableNames());
        assertEquals(SequenceType.createSequenceType("int"), projected.getVariableType(X));
        assertEquals("`value_column`", projected.getColumns().get(0).toString());
        assertTrue(projected.isConsistent());
        assertEquals(7, projected.getDataFrame().first().getInt(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void forReplacementBuildsANewBindingBeforeWrappingRows(boolean nativeExecution) {
        RumbleConfiguration config = RumbleConfiguration.builder()
                .configureRuntime(r -> r.useNativeExecution(nativeExecution))
                .build();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        FlworDataFrame source = input();
        ForClauseIterator plan = new ForClauseIterator(
                new Source(source, dfContext),
                X,
                null,
                false,
                new ConstantRuntimeIterator(
                        ItemFactory.getInstance().createStringItem("replacement"),
                        context(config, ExecutionMode.LOCAL, "string")),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(
                new HashMap<>(Map.of(X, DynamicContext.VariableDependency.FULL)));
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(new DynamicContext(config));
        assertEquals(SequenceType.createSequenceType("string"), result.getVariableType(X));
        assertEquals(SequenceType.createSequenceType("int"), source.getVariableType(X));
        assertTrue(result.isConsistent());
        assertEquals(3, result.getDataFrame().count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void groupingWithNoOutputVariablesKeepsGroupCount(boolean nativeExecution) {
        RumbleConfiguration config = RumbleConfiguration.builder()
                .configureRuntime(r -> r.useNativeExecution(nativeExecution))
                .build();
        RuntimeStaticContext dfContext = context(config, ExecutionMode.DATAFRAME, "item*");
        GroupByClauseIterator plan = new GroupByClauseIterator(
                new Source(input(), dfContext),
                List.of(new GroupByClauseSparkIteratorExpression(
                        null, X, CollationCatalogue.CODEPOINT_COLLATION, null)),
                dfContext);
        plan.setInputAndOutputTupleVariableDependencies(new HashMap<>());
        FlworDataFrame result = (FlworDataFrame) plan.getDataFrame(new DynamicContext(config));
        assertTrue(result.getVariableNames().isEmpty());
        assertEquals(0, result.getDataFrame().schema().fields().length);
        assertTrue(result.isConsistent());
        assertEquals(3, result.getDataFrame().count());
    }

    private static final class Source extends TupleRuntimePlan implements DataFrameRuntimePlan<FlworTuple> {
        private final FlworDataFrame frame;

        Source(FlworDataFrame frame, RuntimeStaticContext context) {
            super(null, context);
            this.frame = frame;
        }

        public FlworDataFrame createNativeDataFrame(DynamicContext context) {
            return this.frame;
        }

        public boolean isSparkJobNeeded() {
            return false;
        }

        public boolean containsClause(org.rumbledb.expressions.flowr.FLWOR_CLAUSES kind) {
            return false;
        }

        public Cursor<FlworTuple> createNativeCursor(DynamicContext context) {
            throw new UnsupportedOperationException();
        }

        public Set<Name> getOutputTupleVariableNames() {
            return new HashSet<>(this.frame.getVariableNames());
        }

        public Map<Name, DynamicContext.VariableDependency> getDynamicContextVariableDependencies() {
            return new HashMap<>();
        }

        protected Map<Name, DynamicContext.VariableDependency> getInputTupleVariableDependencies(
                Map<Name, DynamicContext.VariableDependency> projection) {
            return new HashMap<>();
        }
    }
}
