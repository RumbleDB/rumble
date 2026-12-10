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
package org.rumbledb.runtime.misc;

import java.io.Serial;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.*;
import java.util.Arrays;

import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.CannotAtomizeException;
import org.rumbledb.exceptions.CastException;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.IteratorFlowException;
import org.rumbledb.exceptions.MoreThanOneItemException;
import org.rumbledb.exceptions.OurBadException;
import org.rumbledb.exceptions.UnexpectedTypeException;
import org.rumbledb.expressions.comparison.ComparisonExpression;
import org.rumbledb.expressions.comparison.ComparisonExpression.ComparisonOperator;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.runtime.typing.CastIterator;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

/**
 * This class performs value or general comparison of two items.
 * The difference lies in the way untyped values are cast.
 * The existential quantification logic for general comparison is not handled in this iterator, but in the
 * ComparisonVisitor.
 */
public class ComparisonIterator extends AbstractAtMostOneItemRuntimePlan implements NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ComparisonExpression.ComparisonOperator comparisonOperator;
    private final ItemRuntimePlan leftIterator;
    private final ItemRuntimePlan rightIterator;

    public ComparisonIterator(
            ItemRuntimePlan leftIterator,
            ItemRuntimePlan rightIterator,
            ComparisonExpression.ComparisonOperator comparisonOperator,
            RuntimeStaticContext staticContext) {
        super(Arrays.asList(leftIterator, rightIterator), staticContext);
        this.leftIterator = leftIterator;
        this.rightIterator = rightIterator;
        this.comparisonOperator = comparisonOperator;
    }

    public ComparisonExpression.ComparisonOperator getComparisonOperator() {
        return this.comparisonOperator;
    }

    public boolean isValueEquality() {
        return this.comparisonOperator.equals(ComparisonExpression.ComparisonOperator.VC_EQ)
                || this.comparisonOperator.equals(ComparisonExpression.ComparisonOperator.GC_EQ);
    }

    public ItemRuntimePlan getLeftIterator() {
        return this.leftIterator;
    }

    public ItemRuntimePlan getRightIterator() {
        return this.rightIterator;
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext dynamicContext) {
        // if EMPTY SEQUENCE - eg. () or ((),())
        // this check is added here to provide lazy evaluation: eg. () eq (2,3) = () instead of exception
        Item left;
        try {
            left = this.leftIterator.materializeAtMostOne(dynamicContext);
        } catch (MoreThanOneItemException e) {
            throw new UnexpectedTypeException(
                    "Invalid args. Value comparison can't be performed on sequences with more than 1 items",
                    getMetadata());
        }
        if (left == null) {
            return null;
        }

        Item right;
        try {
            right = this.rightIterator.materializeAtMostOne(dynamicContext);
        } catch (MoreThanOneItemException e) {
            throw new UnexpectedTypeException(
                    "Invalid args. Value comparison can't be performed on sequences with more than 1 items",
                    getMetadata());
        }
        if (right == null) {
            return null;
        }
        return applyComparison(
                left,
                right,
                this.comparisonOperator,
                getRuntimeStaticContext().getDefaultCollation(),
                getMetadata(),
                getRuntimeStaticContext(),
                TimezoneSupport.xqueryImplicitTimezone(dynamicContext, getRuntimeStaticContext()));
    }

    private static Item applyComparison(
            Item left,
            Item right,
            ComparisonOperator operator,
            String activeCollation,
            ExceptionMetadata metadata,
            RuntimeStaticContext staticContext,
            ZoneOffset implicitTimezone) {
        if (left.isArray() || right.isArray()) {
            throw new CannotAtomizeException("Invalid args. Comparison can't be performed on array type", metadata);
        } else if (left.isObject() || right.isObject()) {
            throw new CannotAtomizeException("Invalid args. Comparison can't be performed on object type", metadata);
        } else if (left.isFunction() || right.isFunction()) {
            throw new CannotAtomizeException("Invalid args. Comparison can't be performed on function type", metadata);
        }

        if (operator.isValueComparison()) {
            if (left.isUntypedAtomic()) {
                left = ItemFactory.getInstance().createStringItem(left.getStringValue());
            }
            if (right.isUntypedAtomic()) {
                right = ItemFactory.getInstance().createStringItem(right.getStringValue());
            }
        }
        // otherwise they will be cast to match each other in compareItems, and that method will throw if they are not
        // atomic.

        if (!left.isAtomic()) {
            throw new IteratorFlowException("Invalid comparison expression", metadata);
        }

        if (!Name.DEFAULT_COLLATION_NS.equals(activeCollation)
                && CollationSupport.isStringCollationType(left)
                && CollationSupport.isStringCollationType(right)) {
            int comparison = CollationSupport.compareStrings(
                    left.getStringValue(), right.getStringValue(), activeCollation, metadata);
            return comparisonResultToBooleanItem(comparison, operator, metadata);
        }

        long comparison = compareItems(left, right, operator, metadata, staticContext, implicitTimezone);
        if (comparison == Long.MIN_VALUE) {
            throw new UnexpectedTypeException(
                    " \""
                            + operator
                            + "\": operation not possible with parameters of type \""
                            + left.getDynamicType().toString()
                            + "\" and \""
                            + right.getDynamicType().toString()
                            + "\"",
                    metadata);
        }
        // NaN never compares successfully.
        if ((left.isFloat() || left.isDouble()) && left.isNaN()) {
            return ItemFactory.getInstance()
                    .createBooleanItem(ComparisonOperator.getValueComparisonFromComparison(operator)
                            .equals(ComparisonOperator.VC_NE));
        }
        if ((right.isFloat() || right.isDouble()) && right.isNaN()) {
            return ItemFactory.getInstance()
                    .createBooleanItem(ComparisonOperator.getValueComparisonFromComparison(operator)
                            .equals(ComparisonOperator.VC_NE));
        }
        return comparisonResultToBooleanItem((int) comparison, operator, metadata);
    }

    public static long compareItems(
            Item left, Item right, ComparisonOperator comparisonOperator, ExceptionMetadata ignoredMetadata) {
        return compareItems(left, right, comparisonOperator, ignoredMetadata, null, null);
    }

    public static long compareItems(
            Item left,
            Item right,
            ComparisonOperator comparisonOperator,
            ExceptionMetadata metadata,
            ZoneOffset implicitTimezone) {
        return compareItems(left, right, comparisonOperator, metadata, null, implicitTimezone);
    }

    private static long compareItems(
            Item left,
            Item right,
            ComparisonOperator comparisonOperator,
            ExceptionMetadata ignoredMetadata,
            RuntimeStaticContext staticContext,
            ZoneOffset implicitTimezone) {
        if (left.isUntypedAtomic() && right.isUntypedAtomic()) {
            left = ItemFactory.getInstance().createStringItem(left.getStringValue());
            right = ItemFactory.getInstance().createStringItem(right.getStringValue());
        } else if (left.isUntypedAtomic()) {
            left = castUntypedAtomicToMatch(left, right, ignoredMetadata, staticContext);
        } else if (right.isUntypedAtomic()) {
            right = castUntypedAtomicToMatch(right, left, ignoredMetadata, staticContext);
        }

        if (left.isNull() && right.isNull()) {
            return 0;
        }
        if (left.isNull() && !right.isNull()) {
            return -1;
        }
        if (!left.isNull() && right.isNull()) {
            return 1;
        }
        if (left.isInt() && right.isInt()) {
            return processInt(left.getIntValue(), right.getIntValue());
        }

        // General cases
        if (left.isDouble() && right.isNumeric()) {
            double l = left.getDoubleValue();
            double r;
            if (right.isDouble()) {
                r = right.getDoubleValue();
            } else {
                r = right.castToDoubleValue();
            }
            return processDouble(l, r);
        }
        if (left.isNumeric() && right.isDouble()) {
            double l = left.castToDoubleValue();
            double r = right.getDoubleValue();
            return processDouble(l, r);
        }
        if (left.isFloat() && right.isNumeric()) {
            float l = left.getFloatValue();
            float r;
            if (right.isFloat()) {
                r = right.getFloatValue();
            } else {
                r = right.castToFloatValue();
            }
            return processFloat(l, r);
        }
        if (left.isNumeric() && right.isFloat()) {
            float l;
            float r = right.getFloatValue();
            if (left.isFloat()) {
                l = left.getFloatValue();
            } else {
                l = left.castToFloatValue();
            }
            return processFloat(l, r);
        }
        if (left.isInteger() && right.isInteger()) {
            BigInteger l = left.getIntegerValue();
            BigInteger r = right.getIntegerValue();
            return processInteger(l, r);
        }
        if (left.isDecimal() && right.isDecimal()) {
            BigDecimal l = left.getDecimalValue();
            BigDecimal r = right.getDecimalValue();
            return processDecimal(l, r);
        }
        if (left.isYearMonthDuration() && right.isYearMonthDuration()) {
            Period l = left.getPeriodValue();
            Period r = right.getPeriodValue();
            return processPeriod(l, r);
        }
        if (left.isDayTimeDuration() && right.isDayTimeDuration()) {
            Duration l = left.getDurationValue();
            Duration r = right.getDurationValue();
            return processDuration(l, r);
        }
        if (left.isDuration() && right.isDuration()) {
            switch (comparisonOperator) {
                case VC_EQ:
                case GC_EQ:
                case VC_NE:
                case GC_NE:
                    return processMixedDuration(left, right);
                default:
            }
        }
        if (left.isHexBinary() && right.isHexBinary()) {
            byte[] l = left.getBinaryValue();
            byte[] r = right.getBinaryValue();
            return processBytes(l, r);
        }
        if (left.isBase64Binary() && right.isBase64Binary()) {
            byte[] l = left.getBinaryValue();
            byte[] r = right.getBinaryValue();
            return processBytes(l, r);
        }
        if (left.isTime() && right.isTime()) {
            return processTime(left, right, implicitTimezone);
        }
        if (left.isDate() && right.isDate()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isDateTime() && right.isDateTime()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isGDay() && right.isGDay()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isGMonth() && right.isGMonth()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isGYear() && right.isGYear()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isGMonthDay() && right.isGMonthDay()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isGYearMonth() && right.isGYearMonth()) {
            return processDateTime(left, right, implicitTimezone);
        }
        if (left.isBoolean() && right.isBoolean()) {
            Boolean l = left.getBooleanValue();
            Boolean r = right.getBooleanValue();
            return processBoolean(l, r);
        }
        if (left.isNotation() && right.isNotation()) {
            return switch (comparisonOperator) {
                case VC_EQ, GC_EQ, VC_NE, GC_NE -> left.getNotationValue().equals(right.getNotationValue()) ? 0 : 1;
                default -> Long.MIN_VALUE;
            };
        }
        if (left.isQName() && right.isQName()) {
            switch (comparisonOperator) {
                case VC_EQ:
                case GC_EQ:
                case VC_NE:
                case GC_NE:
                    return left.getQNameValue().equals(right.getQNameValue()) ? 0 : 1;
                default:
                    return Long.MIN_VALUE;
            }
        }
        if (left.isString() && right.isString()) {
            String l = left.getStringValue();
            String r = right.getStringValue();
            return processString(l, r);
        }
        if (left.isAnyURI() && right.isAnyURI()) {
            String l = left.getStringValue();
            String r = right.getStringValue();
            return processString(l, r);
        }
        if (left.isString() && right.isAnyURI()) {
            String l = left.getStringValue();
            String r = right.serialize();
            return processString(l, r);
        }
        if (left.isAnyURI() && right.isString()) {
            String l = left.serialize();
            String r = right.getStringValue();
            return processString(l, r);
        }
        if (left.getContent() && right.getContent()) {
            String l = left.getTextValue();
            String r = right.getTextValue();
            return processString(l, r);
        }
        return Long.MIN_VALUE;
    }

    private static int processDouble(double l, double r) {
        // Positive and negative zero compare equal
        // Each consumer should make sure to override if necessary.
        if (l == 0d && r == 0d) {
            return 0;
        }
        // NaN is greater than all other doubles.
        // Each consumer should make sure to override if necessary.
        return Double.compare(l, r);
    }

    private static Item castUntypedAtomicToMatch(
            Item untyped, Item other, ExceptionMetadata metadata, RuntimeStaticContext staticContext) {
        if (!other.isAtomic()) {
            throw new OurBadException("Expected atomic item when casting xs:untypedAtomic in comparison.", metadata);
        }
        if (other.isUntypedAtomic() || other.isString()) {
            return ItemFactory.getInstance().createStringItem(untyped.getStringValue());
        }
        if (other.isNumeric()) {
            return ItemFactory.getInstance().createDoubleItem(untyped.castToDoubleValue());
        }
        if (other.isQName()) {
            return CastIterator.castItemToType(untyped, BuiltinTypesCatalogue.QNameItem, metadata, staticContext);
        }
        if (other.isBoolean()) {
            return castUntypedAtomicToBoolean(untyped, metadata);
        }
        if (other.isDayTimeDuration()) {
            return ItemFactory.getInstance().createDayTimeDurationItem(untyped.getStringValue());
        }
        if (other.isYearMonthDuration()) {
            return ItemFactory.getInstance().createYearMonthDurationItem(untyped.getStringValue());
        }
        if (other.isDateTime()) {
            return ItemFactory.getInstance().createDateTimeItem(untyped.getStringValue());
        }
        if (other.isDate()) {
            return ItemFactory.getInstance().createDateItem(untyped.getStringValue());
        }
        if (other.isTime()) {
            return ItemFactory.getInstance().createTimeItem(untyped.getStringValue());
        }
        if (other.isAnyURI()) {
            return ItemFactory.getInstance().createAnyURIItem(untyped.getStringValue());
        }
        if (other.isGDay()) {
            return ItemFactory.getInstance().createGDayItem(untyped.getStringValue());
        }
        if (other.isGMonth()) {
            return ItemFactory.getInstance().createGMonthItem(untyped.getStringValue());
        }
        if (other.isGYear()) {
            return ItemFactory.getInstance().createGYearItem(untyped.getStringValue());
        }
        if (other.isGMonthDay()) {
            return ItemFactory.getInstance().createGMonthDayItem(untyped.getStringValue());
        }
        if (other.isGYearMonth()) {
            return ItemFactory.getInstance().createGYearMonthItem(untyped.getStringValue());
        }
        if (other.isHexBinary()) {
            return ItemFactory.getInstance().createHexBinaryItem(untyped.getStringValue());
        }
        if (other.isBase64Binary()) {
            return ItemFactory.getInstance().createBase64BinaryItem(untyped.getStringValue());
        }

        throw new CastException(
                "Cannot cast xs:untypedAtomic value \""
                        + untyped.getStringValue()
                        + "\" to match type "
                        + other.getDynamicType(),
                metadata);
    }

    private static Item castUntypedAtomicToBoolean(Item item, ExceptionMetadata metadata) {
        String value = item.getStringValue().trim();

        if (value.equals("true") || value.equals("1")) {
            return ItemFactory.getInstance().createBooleanItem(true);
        }

        if (value.equals("false") || value.equals("0")) {
            return ItemFactory.getInstance().createBooleanItem(false);
        }

        throw new CastException("Cannot cast \"" + item.getStringValue() + "\" to xs:boolean", metadata);
    }

    private static int processFloat(float l, float r) {
        // Positive and negative zero compare equal
        // Each consumer should make sure to override if necessary.
        if (l == 0f && r == 0f) {
            return 0;
        }
        // NaN is greater than all other floats.
        // Each consumer should make sure to override if necessary.
        return Float.compare(l, r);
    }

    private static int processDecimal(BigDecimal l, BigDecimal r) {
        return l.compareTo(r);
    }

    private static int processInteger(BigInteger l, BigInteger r) {
        return l.compareTo(r);
    }

    private static int processInt(int l, int r) {
        return Integer.compare(l, r);
    }

    private static int processDuration(Duration l, Duration r) {
        return l.compareTo(r);
    }

    /**
     * Two durations are equal iff their months component and their
     * day-time (seconds) component are both equal
     */
    private static int processMixedDuration(Item left, Item right) {
        long leftMonths = left.getPeriodValue().toTotalMonths();
        long rightMonths = right.getPeriodValue().toTotalMonths();
        if (leftMonths != rightMonths) {
            return Long.compare(leftMonths, rightMonths);
        }
        Duration leftDayTime = left.getDayTimeDurationComponent();
        Duration rightDayTime = right.getDayTimeDurationComponent();
        return leftDayTime.compareTo(rightDayTime);
    }

    private static int processPeriod(Period l, Period r) {
        LocalDate baseDate = LocalDate.of(2000, 1, 1);
        return baseDate.plus(l).compareTo(baseDate.plus(r));
    }

    private static int processDateTime(Item left, Item right, ZoneOffset implicitTimezone) {
        OffsetDateTime l = TimezoneSupport.dateTimeWithImplicitTimezone(left, implicitTimezone);
        OffsetDateTime r = TimezoneSupport.dateTimeWithImplicitTimezone(right, implicitTimezone);
        return l.toInstant().compareTo(r.toInstant());
    }

    private static int processTime(Item left, Item right, ZoneOffset implicitTimezone) {
        OffsetTime l = TimezoneSupport.timeWithImplicitTimezone(left, implicitTimezone);
        OffsetTime r = TimezoneSupport.timeWithImplicitTimezone(right, implicitTimezone);
        return l.atDate(LocalDate.EPOCH)
                .toInstant()
                .compareTo(r.atDate(LocalDate.EPOCH).toInstant());
    }

    private static int processBoolean(Boolean l, Boolean r) {
        return Boolean.compare(l, r);
    }

    private static int processString(String l, String r) {
        return CollationSupport.compareByCodePoint(l, r);
    }

    private static int processBytes(byte[] l, byte[] r) {
        int i = 0;
        while (true) {
            if (i == l.length && i == r.length) {
                return 0;
            }
            if (i == l.length) {
                return -1;
            }
            if (i == r.length) {
                return 1;
            }
            int compare = Integer.compare(Byte.toUnsignedInt(l[i]), Byte.toUnsignedInt(r[i]));
            if (compare != 0) {
                return compare;
            }
            ++i;
        }
    }

    private static Item comparisonResultToBooleanItem(
            int comparison, ComparisonExpression.ComparisonOperator comparisonOperator, ExceptionMetadata metadata) {
        // Subclasses should override this method to perform additional typechecks,
        // and then invoke it on super.
        switch (comparisonOperator) {
            case VC_EQ:
            case GC_EQ: {
                return ItemFactory.getInstance().createBooleanItem(comparison == 0);
            }
            case VC_NE:
            case GC_NE: {
                return ItemFactory.getInstance().createBooleanItem(comparison != 0);
            }
            case VC_LT:
            case GC_LT: {
                return ItemFactory.getInstance().createBooleanItem(comparison < 0);
            }
            case VC_LE:
            case GC_LE: {
                return ItemFactory.getInstance().createBooleanItem(comparison <= 0);
            }
            case VC_GT:
            case GC_GT: {
                return ItemFactory.getInstance().createBooleanItem(comparison > 0);
            }
            case VC_GE:
            case GC_GE: {
                return ItemFactory.getInstance().createBooleanItem(comparison >= 0);
            }
        }
        throw new IteratorFlowException("Unrecognized operator found: " + comparisonOperator, metadata);
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        if (this.comparisonOperator.isValueComparison()) {
            NativeClauseContext leftResult = NativeQueryRuntimePlan.generate(this.leftIterator, nativeClauseContext);
            if (leftResult == NativeClauseContext.NoNativeQuery) {
                return NativeClauseContext.NoNativeQuery;
            }
            // Both operands resolve references against the input tuple schema.
            NativeClauseContext rightResult = NativeQueryRuntimePlan.generate(
                    this.rightIterator, new NativeClauseContext(leftResult, null, null));
            if (rightResult == NativeClauseContext.NoNativeQuery) {
                return NativeClauseContext.NoNativeQuery;
            }
            if (SequenceType.Arity.OneOrMore.isSubtypeOf(
                            leftResult.getResultingType().getArity())
                    || SequenceType.Arity.OneOrMore.isSubtypeOf(
                            rightResult.getResultingType().getArity())) {
                return NativeClauseContext.NoNativeQuery;
            }
            // A value comparison cannot compare JSONiq arrays or objects as Spark values.
            if (!leftResult.getResultingType().getItemType().isAtomicItemType()
                    || !rightResult.getResultingType().getItemType().isAtomicItemType()
                    || DataTypes.NullType.equals(leftResult.getOutputSchema())
                    || DataTypes.NullType.equals(rightResult.getOutputSchema())) {
                return NativeClauseContext.NoNativeQuery;
            }
            // Spark may round when it chooses a common decimal or floating-point type.
            var leftPhysicalType = leftResult.getOutputSchema();
            var rightPhysicalType = rightResult.getOutputSchema();
            boolean mixedDecimal = (leftPhysicalType instanceof DecimalType || rightPhysicalType instanceof DecimalType)
                    && !java.util.Objects.equals(leftPhysicalType, rightPhysicalType);
            boolean mixedFloat = (leftResult.hasExactNumericOutput() || rightResult.hasExactNumericOutput())
                    && (leftResult.getResultingType().getItemType().isSubtypeOf(BuiltinTypesCatalogue.floatItem)
                            || rightResult
                                    .getResultingType()
                                    .getItemType()
                                    .isSubtypeOf(BuiltinTypesCatalogue.floatItem));
            if (mixedDecimal || mixedFloat) {
                return NativeClauseContext.NoNativeQuery;
            }
            // TODO: once done type system do proper comparison
            if (!(leftResult.getResultingType() != null
                            && rightResult.getResultingType() != null
                            && leftResult.getResultingType().getItemType().isNumeric()
                            && rightResult.getResultingType().getItemType().isNumeric()
                    || leftResult
                            .getResultingType()
                            .getItemType()
                            .equals(rightResult.getResultingType().getItemType()))) {
                return NativeClauseContext.NoNativeQuery;
            }

            String operator;
            switch (this.comparisonOperator.name()) {
                case "VC_EQ":
                    operator = " = ";
                    break;
                case "VC_NE":
                    operator = " <> ";
                    break;
                case "VC_LE":
                    operator = " <= ";
                    break;
                case "VC_LT":
                    operator = " < ";
                    break;
                case "VC_GE":
                    operator = " >= ";
                    break;
                case "VC_GT":
                    operator = " > ";
                    break;
                default:
                    return NativeClauseContext.NoNativeQuery;
            }
            SequenceType.Arity resultingArity = (leftResult.getResultingType().getArity() == SequenceType.Arity.One
                            && rightResult.getResultingType().getArity() == SequenceType.Arity.One)
                    ? SequenceType.Arity.One
                    : SequenceType.Arity.OneOrZero;
            String query = "( " + leftResult.getResultingQuery() + operator + rightResult.getResultingQuery() + " )";
            return new NativeClauseContext(
                    rightResult, query, new SequenceType(BuiltinTypesCatalogue.booleanItem, resultingArity));
        }
        return NativeClauseContext.NoNativeQuery;
    }
}
