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
package org.rumbledb.runtime.primary;

import java.io.Serial;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.apache.spark.api.java.JavaRDD;
import org.apache.spark.sql.types.ArrayType;
import org.apache.spark.sql.types.DataType;

import lombok.Getter;
import lombok.NonNull;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.IteratorFlowException;
import org.rumbledb.items.structured.HomogeneousItemDataFrame;
import org.rumbledb.runtime.cursor.AbstractLocalCursor;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.flwor.FLWORSchema.ColumnBinding;
import org.rumbledb.runtime.flwor.FlworDataFrameColumn.ColumnFormat;
import org.rumbledb.runtime.flwor.FlworDataFrameUtils;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.DataFrameRuntimePlan;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.LocalRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.plan.RDDRuntimePlan;
import org.rumbledb.types.ItemType;
import org.rumbledb.types.SequenceCardinality;
import org.rumbledb.types.SequenceType;
import org.rumbledb.types.TypeMappings;

public class VariableReferenceIterator extends ItemRuntimePlan
        implements LocalRuntimePlan<Item>, RDDRuntimePlan<Item>, DataFrameRuntimePlan<Item>, NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    @Getter
    private final Name variableName;

    public VariableReferenceIterator(Name variableName, RuntimeStaticContext staticContext) {
        super(List.of(), staticContext);
        this.variableName = variableName;
    }

    @Override
    public Cursor<Item> createNativeCursor(DynamicContext context) {
        return new EvaluationCursor(this.variableName, context, getMetadata());
    }

    @Override
    public JavaRDD<Item> createNativeRDD(DynamicContext context) {
        return context.getVariableValues().getRDDVariableValue(this.variableName, getMetadata());
    }

    @Override
    public HomogeneousItemDataFrame createNativeDataFrame(DynamicContext context) {
        return context.getVariableValues().getDataFrameVariableValue(this.variableName, getMetadata());
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext context) {
        return generateNativeReference(context, this.variableName, getRuntimeStaticContext(), false);
    }

    static NativeClauseContext generateNativeReference(
            NativeClauseContext context, Name variable, RuntimeStaticContext staticContext, boolean singleton) {
        if (context.getInputSchema() == null || variable.equals(Name.CONTEXT_ITEM)) {
            return NativeClauseContext.NoNativeQuery;
        }
        List<ColumnBinding> columns = context.getInputVariableColumns(variable);
        if (columns.isEmpty()) {
            if (!context.getVariable(variable).equals(variable) || context.getContext() == null) {
                return NativeClauseContext.NoNativeQuery;
            }
            List<Item> items = context.getContext().getVariableValues().getLocalBinding(variable);
            if (items == null || items.size() != 1) {
                return NativeClauseContext.NoNativeQuery;
            }
            Item item = items.get(0);
            // Singleton references only translate captured floats, which provide a typed SQL literal.
            return item != null && (!singleton || item.isFloat())
                    ? item.generateNativeQuery(context)
                    : NativeClauseContext.NoNativeQuery;
        }

        SequenceType staticType = staticContext.getStaticType();
        SequenceType bindingType = context.getInputVariableType(variable);
        for (ColumnBinding binding : columns) {
            if (binding.isNativeValue()) {
                return generateNativeColumn(
                        context,
                        binding,
                        bindingType,
                        staticType,
                        singleton,
                        staticContext.getConfiguration().runtime().escapeBackticks());
            }
        }
        return NativeClauseContext.NoNativeQuery;
    }

    private static NativeClauseContext generateNativeColumn(
            NativeClauseContext context,
            ColumnBinding binding,
            SequenceType bindingType,
            SequenceType staticType,
            boolean singleton,
            boolean escapeBackticks) {
        boolean sequence = binding.representation() == ColumnFormat.NATIVE_SEQUENCE;
        DataType physicalType = binding.physicalType();
        DataType itemPhysicalType = sequence ? ((ArrayType) physicalType).elementType() : physicalType;
        SequenceType logicalType = bindingType == null ? staticType : bindingType;
        ItemType itemType = bindingType == null || bindingType.getItemType().isTopmostItemType()
                ? TypeMappings.getItemTypeFromDataFrameDataType(itemPhysicalType)
                : bindingType.getItemType();
        SequenceCardinality cardinality = logicalType == null ? SequenceCardinality.ANY : logicalType.getCardinality();
        if (cardinality == SequenceCardinality.EMPTY) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!sequence && staticType != null && staticType.getArity() == SequenceType.Arity.OneOrZero) {
            cardinality = SequenceCardinality.ZERO_OR_ONE;
        }
        if (!sequence && !cardinality.isSubtypeOf(SequenceCardinality.ZERO_OR_ONE)) {
            // A scalar column can represent a value or the empty sequence.
            cardinality = staticType != null && staticType.getCardinality() == SequenceCardinality.ONE
                    ? SequenceCardinality.ONE
                    : SequenceCardinality.ZERO_OR_ONE;
        }
        boolean atMostOne = cardinality.isSubtypeOf(SequenceCardinality.ZERO_OR_ONE);
        if (singleton && !atMostOne) {
            return NativeClauseContext.NoNativeQuery;
        }

        String sql = FlworDataFrameUtils.quoteIdentifier(binding.columnName(), escapeBackticks);
        if (sequence && atMostOne) {
            // SQL consumers of a singleton expect a scalar. Empty arrays become SQL NULL.
            sql = "try_element_at(" + sql + ", 1)";
            physicalType = itemPhysicalType;
        }
        NativeClauseContext result = new NativeClauseContext(context, sql, new SequenceType(itemType, cardinality));
        result.setOutputSchema(physicalType);
        return result;
    }

    @Override
    public Map<Name, DynamicContext.VariableDependency> getVariableDependencies() {
        Map<Name, DynamicContext.VariableDependency> result = new TreeMap<>();
        result.put(this.variableName, DynamicContext.VariableDependency.FULL);
        return result;
    }

    private static final class EvaluationCursor extends AbstractLocalCursor<Item> {

        private final Name variableName;
        private final DynamicContext context;
        private final ExceptionMetadata metadata;
        private List<Item> items;
        private int currentIndex;

        private EvaluationCursor(
                @NonNull Name variableName, @NonNull DynamicContext context, @NonNull ExceptionMetadata metadata) {
            super(metadata);
            this.variableName = variableName;
            this.context = context;
            this.metadata = metadata;
        }

        @Override
        protected void openLocal() {
            this.items = this.context.getVariableValues().getLocalVariableValue(this.variableName, this.metadata);
            this.currentIndex = 0;
        }

        @Override
        protected boolean hasNextLocal() {
            return this.currentIndex < this.items.size();
        }

        @Override
        protected Item nextLocal() {
            if (!hasNextLocal()) {
                throw new IteratorFlowException(
                        IteratorFlowException.FLOW_EXCEPTION_MESSAGE + this.variableName, this.metadata);
            }
            return this.items.get(this.currentIndex++);
        }

        @Override
        protected void closeLocal() {
            this.items = null;
            this.currentIndex = 0;
        }
    }
}
