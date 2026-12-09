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
package org.rumbledb.runtime.functions.sequences.value;

import java.io.Serial;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.sql.types.ArrayType;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;

import org.rumbledb.api.Item;
import org.rumbledb.compiler.typing.ReturnTypeContext;
import org.rumbledb.context.CollationCatalogue;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.expressions.primary.FunctionCallExpression;
import org.rumbledb.items.structured.HomogeneousItemDataFrame;
import org.rumbledb.runtime.cursor.AbstractLocalCursor;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.flwor.FlworDataFrameColumn;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.misc.AtomicValueComparison;
import org.rumbledb.runtime.misc.AtomicValueComparisonKey;
import org.rumbledb.runtime.misc.CollationSupport;
import org.rumbledb.runtime.misc.TimezoneSupport;
import org.rumbledb.runtime.plan.DataFrameRuntimePlan;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.LocalRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.plan.RDDRuntimePlan;
import org.rumbledb.runtime.primary.VariableReferenceIterator;
import org.rumbledb.runtime.typing.JSONiqValidateIterator;
import org.rumbledb.runtime.typing.TypeInferrenceUtils;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.ItemType;
import org.rumbledb.types.SequenceType;
import org.rumbledb.types.TypeAtomization;

public class DistinctValuesFunctionIterator extends ItemRuntimePlan
        implements LocalRuntimePlan<Item>, RDDRuntimePlan<Item>, DataFrameRuntimePlan<Item>, NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ItemRuntimePlan sequenceIterator;

    public DistinctValuesFunctionIterator(List<ItemRuntimePlan> arguments, RuntimeStaticContext staticContext) {
        super(arguments, staticContext);
        this.sequenceIterator = arguments.get(0);
    }

    @Override
    public Cursor<Item> createNativeCursor(DynamicContext context) {
        return new DistinctLocalCursor(
                this.sequenceIterator, getCollationPlan(), context, getRuntimeStaticContext(), getMetadata());
    }

    private ItemRuntimePlan getCollationPlan() {
        return this.getChildren().size() > 1 ? this.getChild(1) : null;
    }

    @Override
    public JavaRDD<Item> createNativeRDD(DynamicContext dynamicContext) {
        String collation = CollationSupport.resolveCollationArgument(
                getCollationPlan(), dynamicContext, getRuntimeStaticContext(), getMetadata());
        ZoneOffset implicitTimezone = TimezoneSupport.xqueryImplicitTimezone(dynamicContext, getRuntimeStaticContext());
        ExceptionMetadata metadata = getMetadata();
        JavaRDD<Item> childRDD = this.sequenceIterator.getRDD(dynamicContext);
        return childRDD.map(item -> new AtomicValueComparisonKey(item, collation, metadata, implicitTimezone))
                .distinct()
                .map(AtomicValueComparisonKey::getItem);
    }

    @Override
    public HomogeneousItemDataFrame createNativeDataFrame(DynamicContext dynamicContext) {
        JavaRDD<Item> rdd = createNativeRDD(dynamicContext);
        ItemType itemType = getStaticType().getItemType();
        if (!itemType.isCompatibleWithDataFrames(getConfiguration())) {
            itemType = TypeInferrenceUtils.inferItemTypeOfRDDItems(
                    rdd, getMetadata(), TypeInferrenceUtils.TypeMergeMode.LAX);
        }
        return JSONiqValidateIterator.convertRDDToValidDataFrame(
                rdd, itemType, dynamicContext, true, getRuntimeStaticContext());
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        StructType schema = nativeClauseContext.getInputSchema();
        if (!(this.sequenceIterator instanceof VariableReferenceIterator variable)
                || schema == null
                || getCollationPlan() != null) {
            return NativeClauseContext.NoNativeQuery;
        }
        // A SQL array can also represent a single JSONiq array item. Only use native sequence columns.
        Name binding = nativeClauseContext.getVariable(variable.getVariableName());
        String column =
                new FlworDataFrameColumn(binding, FlworDataFrameColumn.ColumnFormat.NATIVE_SEQUENCE).getColumnName();
        var columnIndex = schema.getFieldIndex(column);
        if (columnIndex.isEmpty()) {
            return NativeClauseContext.NoNativeQuery;
        }
        StructField field = schema.fields()[(int) columnIndex.get()];
        if (!(field.dataType() instanceof ArrayType arrayType)
                || arrayType.containsNull()
                || !supportsNativeDistinct(variable.getStaticType().getItemType(), arrayType.elementType())) {
            return NativeClauseContext.NoNativeQuery;
        }
        NativeClauseContext sequenceQuery = variable.generateNativeQuery(nativeClauseContext);
        if (sequenceQuery == NativeClauseContext.NoNativeQuery
                || !sequenceQuery.getResultingType().getCardinality().allowsMany()) {
            return NativeClauseContext.NoNativeQuery;
        }
        String resultingQuery = "array_distinct(" + sequenceQuery.getResultingQuery() + ")";
        if (field.nullable()) {
            // A SQL NULL in place of the whole sequence represents the empty sequence.
            resultingQuery = "coalesce(" + resultingQuery + ", array())";
        }
        return new NativeClauseContext(sequenceQuery, resultingQuery, sequenceQuery.getResultingType());
    }

    private boolean supportsNativeDistinct(ItemType itemType, DataType elementType) {
        if (itemType.isUnionType()) {
            return false;
        }
        if (DataTypes.BooleanType.equals(elementType)) {
            return itemType.isSubtypeOf(BuiltinTypesCatalogue.booleanItem);
        }
        if (DataTypes.StringType.equals(elementType)) {
            return itemType.isSubtypeOf(BuiltinTypesCatalogue.stringItem)
                    && CollationCatalogue.CODEPOINT_COLLATION.equals(
                            getRuntimeStaticContext().getDefaultCollation());
        }
        return itemType.isSubtypeOf(BuiltinTypesCatalogue.decimalItem)
                && (elementType instanceof DecimalType
                        || DataTypes.ByteType.equals(elementType)
                        || DataTypes.ShortType.equals(elementType)
                        || DataTypes.IntegerType.equals(elementType)
                        || DataTypes.LongType.equals(elementType));
    }

    private static final class DistinctLocalCursor extends AbstractLocalCursor<Item> {

        private final ItemRuntimePlan sequencePlan;
        private final ItemRuntimePlan collationPlan;
        private final DynamicContext context;
        private final RuntimeStaticContext staticContext;
        private final ExceptionMetadata metadata;
        private final ZoneOffset implicitTimezone;
        private final List<Item> seen = new ArrayList<>();
        private Cursor<Item> sequenceCursor;
        private Item nextResult;
        private String activeCollation;

        private DistinctLocalCursor(
                ItemRuntimePlan sequencePlan,
                ItemRuntimePlan collationPlan,
                DynamicContext context,
                RuntimeStaticContext staticContext,
                ExceptionMetadata metadata) {
            super(metadata);
            this.sequencePlan = sequencePlan;
            this.collationPlan = collationPlan;
            this.context = context;
            this.staticContext = staticContext;
            this.metadata = metadata;
            this.implicitTimezone = TimezoneSupport.xqueryImplicitTimezone(context, staticContext);
        }

        @Override
        protected void openLocal() {
            this.activeCollation = CollationSupport.resolveCollationArgument(
                    this.collationPlan, this.context, this.staticContext, this.metadata);
            this.sequenceCursor = this.sequencePlan.getCursor(this.context);
            advance();
        }

        private void advance() {
            this.nextResult = null;
            while (this.sequenceCursor.hasNext()) {
                Item item = this.sequenceCursor.next();
                if (!containsEquivalentValue(item)) {
                    this.seen.add(item);
                    this.nextResult = item;
                    return;
                }
            }
        }

        private boolean containsEquivalentValue(Item candidate) {
            for (Item previous : this.seen) {
                if (AtomicValueComparison.equal(
                        previous, candidate, this.activeCollation, this.metadata, this.implicitTimezone)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        protected boolean hasNextLocal() {
            return this.nextResult != null;
        }

        @Override
        protected Item nextLocal() {
            if (this.nextResult == null) {
                throw invalidState("No more distinct values are available.");
            }
            Item result = this.nextResult;
            advance();
            return result;
        }

        @Override
        protected void closeLocal() {
            if (this.sequenceCursor != null) {
                this.sequenceCursor.close();
                this.sequenceCursor = null;
            }
            this.seen.clear();
            this.nextResult = null;
        }
    }

    /** The atomized values: equal values are merged, but a value remains. */
    public static Optional<SequenceType> inferReturnType(FunctionCallExpression call, ReturnTypeContext context) {
        SequenceType values = TypeAtomization.inferType(context.argumentType(0));
        return Optional.of(
                new SequenceType(values.getItemType(), values.getCardinality().grouped()));
    }
}
