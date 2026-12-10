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
package org.rumbledb.runtime.functions.sequences.aggregate;

import java.io.Serial;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.flwor.FlworDataFrameColumn.ColumnFormat;
import org.rumbledb.runtime.flwor.FlworDataFrameUtils;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.functions.sequences.general.SubsequenceFunctionIterator;
import org.rumbledb.runtime.misc.RangeOperationIterator;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.primary.AtMostOneItemVariableReferenceIterator;
import org.rumbledb.runtime.primary.VariableReferenceIterator;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

public class CountFunctionIterator extends AbstractAtMostOneItemRuntimePlan implements NativeQueryRuntimePlan {
    /**
     *
     */
    @Serial
    private static final long serialVersionUID = 1L;

    public CountFunctionIterator(List<ItemRuntimePlan> arguments, RuntimeStaticContext staticContext) {
        super(arguments, staticContext);
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext context) {
        ItemRuntimePlan iterator = this.getChild(0);

        // the count($x) case is treated separately because we can short-circuit the
        // count, e.g., if it comes from the group-by aggregation of a non-grouping
        // key.
        if (iterator instanceof VariableReferenceIterator expr) {
            // this.hasNext = false;
            return context.getVariableValues().getVariableCount(expr.getVariableName(), getMetadata());
        }
        return computeCount(iterator, context, getMetadata());
    }

    public static Item computeCount(ItemRuntimePlan iterator, DynamicContext context, ExceptionMetadata metadata) {
        // A direct range has max(last - first + 1, 0) items; counting need not generate them.
        if (iterator instanceof RangeOperationIterator range) {
            return ItemFactory.getInstance()
                    .createIntegerItem(range.getBounds(context).size());
        }
        if (iterator instanceof SubsequenceFunctionIterator subsequence) {
            BigInteger rangeCount = subsequence.getRangeCount(context);
            if (rangeCount != null) {
                return ItemFactory.getInstance().createIntegerItem(rangeCount);
            }
        }
        if (iterator.getRuntimeStaticContext().getExecutionMode().isDataFrame()) {
            return computeDataFrame(iterator, context);
        } else if (iterator.getRuntimeStaticContext().getExecutionMode().isRDDOrDataFrame()) {
            return computeRDD(iterator, context);
        } else {
            return computeLocalCount(iterator, context);
        }
    }

    private static Item computeLocalCount(ItemRuntimePlan plan, DynamicContext context) {
        long result = 0;
        try (Cursor<Item> cursor = plan.getCursor(context)) {
            while (cursor.hasNext()) {
                cursor.next();
                result++;
            }
        }
        return ItemFactory.getInstance().createLongItem(result);
    }

    private static Item computeRDD(ItemRuntimePlan iterator, DynamicContext context) {
        long count = iterator.getRDD(context).count();
        return ItemFactory.getInstance().createLongItem(count);
    }

    private static Item computeDataFrame(ItemRuntimePlan iterator, DynamicContext context) {
        return ItemFactory.getInstance()
                .createLongItem(iterator.getDataFrame(context).getDataFrame().count());
    }

    @Override
    public Map<Name, DynamicContext.VariableDependency> getVariableDependencies() {
        if (this.getChild(0) instanceof VariableReferenceIterator expr) {
            Map<Name, DynamicContext.VariableDependency> result = new TreeMap<>();
            result.put(expr.getVariableName(), DynamicContext.VariableDependency.COUNT);
            return result;
        } else {
            return super.getVariableDependencies();
        }
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        ItemRuntimePlan child = this.getChild(0);
        Name variable = null;
        if (child instanceof VariableReferenceIterator reference) {
            variable = reference.getVariableName();
        } else if (child instanceof AtMostOneItemVariableReferenceIterator reference) {
            variable = reference.getVariableName();
        }
        if (variable != null && nativeClauseContext.getInputSchema() != null) {
            for (var binding : nativeClauseContext.getInputVariableColumns(variable)) {
                if (binding.representation() == ColumnFormat.COUNT) {
                    String sql = FlworDataFrameUtils.quoteIdentifier(
                            binding.columnName(), getConfiguration().runtime().escapeBackticks());
                    NativeClauseContext result = new NativeClauseContext(
                            nativeClauseContext, sql, SequenceType.createSequenceType("integer"));
                    result.setOutputSchema(binding.physicalType());
                    return result;
                }
            }
        }
        NativeClauseContext nativeChildQuery = NativeQueryRuntimePlan.generate(child, nativeClauseContext);
        if (nativeChildQuery != NativeClauseContext.NoNativeQuery) {
            if (nativeChildQuery.getResultingQuery().trim().startsWith("explode")) {
                return new NativeClauseContext(
                        nativeClauseContext,
                        "size"
                                + nativeChildQuery
                                        .getResultingQuery()
                                        .substring(nativeChildQuery
                                                        .getResultingQuery()
                                                        .indexOf("explode")
                                                + 7),
                        new SequenceType(BuiltinTypesCatalogue.integerItem, SequenceType.Arity.One));
            } else if (nativeChildQuery.getResultingType().getArity().equals(SequenceType.Arity.One)) {
                return new NativeClauseContext(
                        nativeChildQuery,
                        "1",
                        new SequenceType(BuiltinTypesCatalogue.integerItem, SequenceType.Arity.One));
            } else if (nativeChildQuery.getResultingType().getArity().equals(SequenceType.Arity.OneOrZero)) {
                return new NativeClauseContext(
                        nativeChildQuery,
                        "CASE WHEN (" + nativeChildQuery.getResultingQuery() + ") IS NULL THEN 0 ELSE 1 END",
                        new SequenceType(BuiltinTypesCatalogue.integerItem, SequenceType.Arity.One));
            } else {
                return new NativeClauseContext(
                        nativeChildQuery,
                        "coalesce(array_size(" + nativeChildQuery.getResultingQuery() + "), 0)",
                        new SequenceType(BuiltinTypesCatalogue.integerItem, SequenceType.Arity.One));
            }
        }
        return NativeClauseContext.NoNativeQuery;
    }
}
