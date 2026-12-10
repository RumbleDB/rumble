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
import java.util.Optional;
import java.util.TreeMap;

import org.apache.spark.api.java.JavaRDD;

import org.rumbledb.api.Item;
import org.rumbledb.compiler.typing.ReturnTypeContext;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.InvalidArgumentTypeException;
import org.rumbledb.expressions.primary.FunctionCallExpression;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.items.structured.HomogeneousItemDataFrame;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.arithmetics.AdditiveOperationIterator;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.dataframe.ItemRuntimeDataFrameFactory;
import org.rumbledb.runtime.flwor.FlworDataFrameUtils;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.primary.VariableReferenceIterator;
import org.rumbledb.spark.SparkSessionManager;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;
import org.rumbledb.types.TypeAtomization;

public class SumFunctionIterator extends AbstractAtMostOneItemRuntimePlan implements NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    public SumFunctionIterator(List<ItemRuntimePlan> arguments, RuntimeStaticContext staticContext) {
        super(arguments, staticContext);
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext context) {
        Item zeroElement = this.getChildren().size() > 1
                ? this.getChild(1).materializeFirstOrNull(context)
                : ItemFactory.getInstance().createIntegerItem(BigInteger.ZERO);
        return computeSum(zeroElement, this.getChild(0), context, getMetadata());
    }

    public static Item computeSum(
            Item zeroElement, ItemRuntimePlan iterator, DynamicContext context, ExceptionMetadata metadata) {
        if (iterator.getRuntimeStaticContext().getExecutionMode().isDataFrame()) {
            return computeDataFrame(zeroElement, iterator, context, metadata);
        } else if (iterator.getRuntimeStaticContext().getExecutionMode().isRDDOrDataFrame()) {
            return computeRDD(zeroElement, iterator, context, metadata);
        } else {
            return computeLocalSum(zeroElement, iterator, context, metadata);
        }
    }

    private static Item computeLocalSum(
            Item zeroElement, ItemRuntimePlan plan, DynamicContext context, ExceptionMetadata metadata) {
        Item result = null;
        try (Cursor<Item> cursor = plan.getCursor(context)) {
            while (cursor.hasNext()) {
                result = addToSum(result, cursor.next(), metadata);
            }
        }
        if (result == null) {
            result = zeroElement;
        }
        return result;
    }

    static Item addToSum(Item currentSum, Item nextValue, ExceptionMetadata metadata) {
        if (nextValue.isUntypedAtomic()) {
            nextValue = ItemFactory.getInstance().createDoubleItem(nextValue.castToDoubleValue());
        }
        if (!nextValue.isNumeric() && !nextValue.isDayTimeDuration() && !nextValue.isYearMonthDuration()) {
            throw new InvalidArgumentTypeException(
                    "sum() requires numeric values, xs:dayTimeDuration values or xs:yearMonthDuration values; got "
                            + nextValue.getDynamicType(),
                    metadata);
        }
        // The running sum is always a converted input or an addition result, so it is never untyped.
        if (currentSum == null) {
            return nextValue;
        }
        Item result = AdditiveOperationIterator.processItem(currentSum, nextValue, false);
        if (result == null) {
            throw new InvalidArgumentTypeException(
                    " \"+\": operation not possible with parameters of type \""
                            + currentSum.getDynamicType().toString()
                            + "\" and \""
                            + nextValue.getDynamicType().toString()
                            + "\"",
                    metadata);
        }
        return result;
    }

    private static Item computeRDD(
            Item zeroElement, ItemRuntimePlan iterator, DynamicContext context, ExceptionMetadata metadata) {
        // Validate and convert each input even when reduce() receives only one item.
        JavaRDD<Item> rdd = iterator.getRDD(context).map(value -> addToSum(null, value, metadata));
        if (rdd.isEmpty()) {
            return zeroElement;
        }
        return rdd.reduce((sum, value) -> addToSum(sum, value, metadata));
    }

    private static Item computeDataFrame(
            Item zeroElement, ItemRuntimePlan iterator, DynamicContext context, ExceptionMetadata metadata) {
        HomogeneousItemDataFrame df = ItemRuntimeDataFrameFactory.INSTANCE.fromPlan(iterator, context);
        if (df.isEmptySequence()) {
            return zeroElement;
        }
        if (!df.getItemType().isNumeric()) {
            return computeRDD(zeroElement, iterator, context, metadata);
        }
        String input = FlworDataFrameUtils.createTempView(df.getDataFrame());
        HomogeneousItemDataFrame summedDF = df.evaluateSQL(
                String.format(
                        "SELECT SUM(`%s`) as `%s` FROM %s",
                        SparkSessionManager.nonObjectJSONiqItemColumnName,
                        SparkSessionManager.nonObjectJSONiqItemColumnName,
                        input),
                df.getItemType());
        return summedDF.getExactlyOneItem();
    }

    @Override
    public Map<Name, DynamicContext.VariableDependency> getVariableDependencies() {
        if (this.getChild(0) instanceof VariableReferenceIterator expr) {
            Map<Name, DynamicContext.VariableDependency> result =
                    new TreeMap<Name, DynamicContext.VariableDependency>();
            result.put(expr.getVariableName(), DynamicContext.VariableDependency.SUM);
            return result;
        } else {
            return super.getVariableDependencies();
        }
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        NativeClauseContext childContext = NativeQueryRuntimePlan.generate(this.getChild(0), nativeClauseContext);
        if (childContext == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!childContext.getResultingType().getItemType().isSubtypeOf(BuiltinTypesCatalogue.decimalItem)) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (SequenceType.Arity.OneOrMore.isSubtypeOf(
                childContext.getResultingType().getArity())) {
            if (childContext.getOutputSchema() instanceof org.apache.spark.sql.types.ArrayType) {
                // The fixed-precision SQL accumulator can round or overflow a native numeric sequence.
                return NativeClauseContext.NoNativeQuery;
            }
            return new NativeClauseContext(
                    childContext,
                    String.format(
                            "aggregate(%s, decimal(0), (x, y) -> decimal(x + y))", childContext.getResultingQuery()),
                    SequenceType.createSequenceType("integer"));
        }
        // An empty input uses the default or explicit zero value.
        return childContext.getResultingType().getArity() == SequenceType.Arity.One
                ? childContext
                : NativeClauseContext.NoNativeQuery;
    }

    /**
     * The sum of a non-empty input is one item of its normalized type; an empty input returns the zero argument
     * instead.
     */
    public static Optional<SequenceType> inferReturnType(FunctionCallExpression call, ReturnTypeContext context) {
        SequenceType inputType = AggregateTyping.validateStrictInput(call, context, "fn:sum");
        SequenceType zeroType = context.argumentTypes().size() > 1
                ? context.argumentType(1)
                : new SequenceType(BuiltinTypesCatalogue.integerItem);
        if (!zeroType.isEmptySequence() && TypeAtomization.containsNodeOrArray(zeroType.getItemType())) {
            zeroType = TypeAtomization.inferType(zeroType);
            // The zero parameter is atomic?: successful function conversion has
            // already excluded multiple typed values before sum is evaluated.
            zeroType = new SequenceType(
                    zeroType.getItemType(), zeroType.getCardinality().atMostOne());
        }
        if (inputType.isEmptySequence()) {
            return Optional.of(zeroType);
        }
        SequenceType sumType = new SequenceType(inputType.getItemType());
        if (!inputType.getCardinality().allowsZero()) {
            return Optional.of(sumType);
        }
        return Optional.of(sumType.leastCommonSupertypeWith(zeroType));
    }
}
