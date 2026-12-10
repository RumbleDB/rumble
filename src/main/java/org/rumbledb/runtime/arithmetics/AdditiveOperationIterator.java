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
package org.rumbledb.runtime.arithmetics;

import java.io.Serial;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.Arrays;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.CannotAtomizeException;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.MoreThanOneItemException;
import org.rumbledb.exceptions.UnexpectedTypeException;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.misc.TimezoneSupport;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.ItemType;
import org.rumbledb.types.SequenceType;
import org.rumbledb.types.SequenceType.Arity;

public class AdditiveOperationIterator extends AbstractAtMostOneItemRuntimePlan implements NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    private final boolean isMinus;
    private final ItemRuntimePlan leftIterator;
    private final ItemRuntimePlan rightIterator;

    public AdditiveOperationIterator(
            ItemRuntimePlan leftIterator,
            ItemRuntimePlan rightIterator,
            boolean isMinus,
            RuntimeStaticContext staticContext) {
        super(Arrays.asList(leftIterator, rightIterator), staticContext);
        this.leftIterator = leftIterator;
        this.rightIterator = rightIterator;
        this.isMinus = isMinus;
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext dynamicContext) {
        Item left;
        Item right;
        try {
            left = this.leftIterator.materializeAtMostOne(dynamicContext);
        } catch (MoreThanOneItemException e) {
            throw new UnexpectedTypeException(
                    "Addition expression requires at most one item in its left input sequence.", getMetadata());
        }
        try {
            right = this.rightIterator.materializeAtMostOne(dynamicContext);
        } catch (MoreThanOneItemException e) {
            throw new UnexpectedTypeException(
                    "Addition expression requires at most one item in its right input sequence.", getMetadata());
        }
        return applyOperator(
                left,
                right,
                this.isMinus,
                getMetadata(),
                TimezoneSupport.xqueryImplicitTimezone(dynamicContext, getRuntimeStaticContext()));
    }

    private static Item applyOperator(
            Item left, Item right, boolean isMinus, ExceptionMetadata metadata, ZoneOffset implicitTimezone) {
        // if left or right equals empty sequence, return empty sequence
        if (left == null || right == null) {
            return null;
        }
        if (!left.isAtomic()) {
            String message = String.format(
                    "Can not atomize an %1$s item: an %1$s has probably been passed where "
                            + "an atomic value is expected (e.g., as a key, or to a function expecting an atomic item)",
                    left.getDynamicType().toString());
            throw new CannotAtomizeException(message, metadata);
        }
        if (!right.isAtomic()) {
            String message = String.format(
                    "Can not atomize an %1$s item: an %1$s has probably been passed where "
                            + "an atomic value is expected (e.g., as a key, or to a function expecting an atomic item)",
                    right.getDynamicType().toString());
            throw new CannotAtomizeException(message, metadata);
        }
        if (left.isUntypedAtomic()) {
            left = ItemFactory.getInstance().createDoubleItem(left.castToDoubleValue());
        }
        if (right.isUntypedAtomic()) {
            right = ItemFactory.getInstance().createDoubleItem(right.castToDoubleValue());
        }
        Item result = processItem(left, right, isMinus, implicitTimezone);
        if (result == null) {
            throw new UnexpectedTypeException(
                    " \"+\": operation not possible with parameters of type \""
                            + left.getDynamicType().toString()
                            + "\" and \""
                            + right.getDynamicType().toString()
                            + "\"",
                    metadata);
        }
        return result;
    }

    public static Item processItem(Item left, Item right, boolean isMinus) {
        return processItem(left, right, isMinus, null);
    }

    private static Item processItem(Item left, Item right, boolean isMinus, ZoneOffset implicitTimezone) {
        if (left.isInt() && right.isInt()) {
            if (right.isInt()
                    && (left.getIntValue() < Integer.MAX_VALUE / 2
                            && left.getIntValue() > -Integer.MAX_VALUE / 2
                            && right.getIntValue() > -Integer.MAX_VALUE / 2
                            && right.getIntValue() < Integer.MAX_VALUE / 2)) {
                return processInt(left.getIntValue(), right.getIntValue(), isMinus);
            }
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
            return processDouble(l, r, isMinus);
        }
        if (right.isDouble() && left.isNumeric()) {
            double l = left.castToDoubleValue();
            double r = right.getDoubleValue();
            return processDouble(l, r, isMinus);
        }
        if (left.isFloat() && right.isNumeric()) {
            float l = left.getFloatValue();
            float r;
            if (right.isFloat()) {
                r = right.getFloatValue();
            } else {
                r = right.castToFloatValue();
            }
            return processFloat(l, r, isMinus);
        }
        if (right.isFloat() && left.isNumeric()) {
            float l = left.castToFloatValue();
            float r = right.getFloatValue();
            return processFloat(l, r, isMinus);
        }
        if (left.isInteger() && right.isInteger()) {
            BigInteger l = left.getIntegerValue();
            BigInteger r = right.getIntegerValue();
            return processInteger(l, r, isMinus);
        }
        if (left.isDecimal() && right.isDecimal()) {
            BigDecimal l = left.getDecimalValue();
            BigDecimal r = right.getDecimalValue();
            return processDecimal(l, r, isMinus);
        }
        if (left.isYearMonthDuration() && right.isYearMonthDuration()) {
            Period l = left.getPeriodValue();
            Period r = right.getPeriodValue();
            return processYearMonthDuration(l, r, isMinus);
        }
        if (left.isDayTimeDuration() && right.isDayTimeDuration()) {
            Duration l = left.getDurationValue();
            Duration r = right.getDurationValue();
            return processDayTimeDuration(l, r, isMinus);
        }
        if (left.isDate() && right.isYearMonthDuration()) {
            OffsetDateTime l = left.getDateTimeValue();
            Period r = right.getPeriodValue();
            return processDateTimeDurationDate(l, r, isMinus, left.hasTimeZone());
        }
        if (left.isDate() && right.isDayTimeDuration()) {
            OffsetDateTime l = left.getDateTimeValue();
            Duration r = right.getDurationValue();
            return processDateTimeDurationDate(l, r, isMinus, left.hasTimeZone());
        }
        if (left.isYearMonthDuration() && right.isDate()) {
            if (!isMinus) {
                Period l = left.getPeriodValue();
                OffsetDateTime r = right.getDateTimeValue();
                return processDateTimeDurationDate(r, l, isMinus, right.hasTimeZone());
            }
        }
        if (left.isDayTimeDuration() && right.isDate()) {
            if (!isMinus) {
                Duration l = left.getDurationValue();
                OffsetDateTime r = right.getDateTimeValue();
                return processDateTimeDurationDate(r, l, isMinus, right.hasTimeZone());
            }
        }
        if (left.isTime() && right.isDayTimeDuration()) {
            OffsetTime l = left.getTimeValue();
            Duration r = right.getDurationValue();
            return processDateTimeDurationTime(l, r, isMinus, left.hasTimeZone());
        }
        if (left.isDayTimeDuration() && right.isTime()) {
            if (!isMinus) {
                Duration l = left.getDurationValue();
                OffsetTime r = right.getTimeValue();
                return processDateTimeDurationTime(r, l, isMinus, right.hasTimeZone());
            }
        }
        if (left.isDateTime() && right.isYearMonthDuration()) {
            OffsetDateTime l = left.getDateTimeValue();
            Period r = right.getPeriodValue();
            return processDateTimeDurationDateTime(l, r, isMinus, left.hasTimeZone());
        }
        if (left.isDateTime() && right.isDayTimeDuration()) {
            OffsetDateTime l = left.getDateTimeValue();
            Duration r = right.getDurationValue();
            return processDateTimeDurationDateTime(l, r, isMinus, left.hasTimeZone());
        }
        if (left.isYearMonthDuration() && right.isDateTime()) {
            if (!isMinus) {
                Period l = left.getPeriodValue();
                OffsetDateTime r = right.getDateTimeValue();
                return processDateTimeDurationDateTime(r, l, false, right.hasTimeZone());
            }
        }
        if (left.isDayTimeDuration() && right.isDateTime()) {
            if (!isMinus) {
                Duration l = left.getDurationValue();
                OffsetDateTime r = right.getDateTimeValue();
                return processDateTimeDurationDateTime(r, l, false, right.hasTimeZone());
            }
        }
        if (left.isDate() && right.isDate()) {
            if (isMinus) {

                return processDateTimeDayTime(left, right, implicitTimezone);
            }
        }
        if (left.isTime() && right.isTime()) {
            if (isMinus) {

                return processTimeDayTime(left, right, implicitTimezone);
            }
        }
        if (left.isDateTime() && right.isDateTime()) {
            if (isMinus) {
                return processDateTimeDayTime(left, right, implicitTimezone);
            }
        }
        return null;
    }

    private static Item processDouble(double l, double r, boolean isMinus) {
        if (isMinus) {
            return ItemFactory.getInstance().createDoubleItem(l - r);
        } else {
            return ItemFactory.getInstance().createDoubleItem(l + r);
        }
    }

    private static Item processFloat(float l, float r, boolean isMinus) {
        if (isMinus) {
            return ItemFactory.getInstance().createFloatItem(l - r);
        } else {
            return ItemFactory.getInstance().createFloatItem(l + r);
        }
    }

    private static Item processDecimal(BigDecimal l, BigDecimal r, boolean isMinus) {
        if (isMinus) {
            return ItemFactory.getInstance().createDecimalItem(l.subtract(r));
        } else {
            return ItemFactory.getInstance().createDecimalItem(l.add(r));
        }
    }

    private static Item processInteger(BigInteger l, BigInteger r, boolean isMinus) {
        if (isMinus) {
            return ItemFactory.getInstance().createIntegerItem(l.subtract(r));
        } else {
            return ItemFactory.getInstance().createIntegerItem(l.add(r));
        }
    }

    private static Item processInt(int l, int r, boolean isMinus) {
        if (isMinus) {
            return ItemFactory.getInstance().createIntItem(l - r);
        } else {
            return ItemFactory.getInstance().createIntItem(l + r);
        }
    }

    private static Item processYearMonthDuration(Period l, Period r, boolean isMinus) {
        return ItemFactory.getInstance().createYearMonthDurationItem(isMinus ? l.minus(r) : l.plus(r));
    }

    private static Item processDayTimeDuration(Duration l, Duration r, boolean isMinus) {
        return ItemFactory.getInstance().createDayTimeDurationItem(isMinus ? l.minus(r) : l.plus(r));
    }

    private static Item processDateTimeDayTime(Item left, Item right, ZoneOffset implicitTimezone) {
        OffsetDateTime l = TimezoneSupport.dateTimeWithImplicitTimezone(left, implicitTimezone);
        OffsetDateTime r = TimezoneSupport.dateTimeWithImplicitTimezone(right, implicitTimezone);
        return ItemFactory.getInstance().createDayTimeDurationItem(Duration.between(r, l));
    }

    private static Item processTimeDayTime(Item left, Item right, ZoneOffset implicitTimezone) {
        OffsetTime l = TimezoneSupport.timeWithImplicitTimezone(left, implicitTimezone);
        OffsetTime r = TimezoneSupport.timeWithImplicitTimezone(right, implicitTimezone);
        return ItemFactory.getInstance().createDayTimeDurationItem(Duration.between(r, l));
    }

    private static Item processDateTimeDurationDate(OffsetDateTime l, Duration r, boolean isMinus, boolean timeZone) {
        return ItemFactory.getInstance().createDateItem(isMinus ? l.minus(r) : l.plus(r), timeZone);
    }

    private static Item processDateTimeDurationDate(OffsetDateTime l, Period r, boolean isMinus, boolean timeZone) {
        return ItemFactory.getInstance().createDateItem(isMinus ? l.minus(r) : l.plus(r), timeZone);
    }

    private static Item processDateTimeDurationTime(OffsetTime l, Duration r, boolean isMinus, boolean timeZone) {
        if (isMinus) {
            return ItemFactory.getInstance().createTimeItem(l.minus(r), timeZone);
        } else {
            return ItemFactory.getInstance().createTimeItem(l.plus(r), timeZone);
        }
    }

    private static Item processDateTimeDurationDateTime(
            OffsetDateTime l, Duration r, boolean isMinus, boolean timeZone) {
        return ItemFactory.getInstance().createDateTimeItem(isMinus ? l.minus(r) : l.plus(r), timeZone);
    }

    private static Item processDateTimeDurationDateTime(OffsetDateTime l, Period r, boolean isMinus, boolean timeZone) {
        return ItemFactory.getInstance().createDateTimeItem(isMinus ? l.minus(r) : l.plus(r), timeZone);
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        // SQL addition and subtraction propagate NULL for empty optional operands.
        NativeClauseContext leftResult = NativeQueryRuntimePlan.generate(this.leftIterator, nativeClauseContext);
        if (leftResult == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!leftResult.getResultingType().getArity().isSubtypeOf(Arity.OneOrZero)) {
            return NativeClauseContext.NoNativeQuery;
        }
        NativeClauseContext rightResult = NativeQueryRuntimePlan.generate(this.rightIterator, nativeClauseContext);
        if (rightResult == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!rightResult.getResultingType().getArity().isSubtypeOf(Arity.OneOrZero)) {
            return NativeClauseContext.NoNativeQuery;
        }
        ItemType resultType;
        String leftQuery = leftResult.getResultingQuery();
        String rightQuery = rightResult.getResultingQuery();
        if (leftResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("double?"))
                && rightResult.getResultingType().getItemType().isNumeric()) {
            if (!rightResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("double?"))) {
                rightQuery = "(CAST (" + rightQuery + " AS DOUBLE))";
            }
            resultType = BuiltinTypesCatalogue.doubleItem;
        } else if (rightResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("double?"))
                && leftResult.getResultingType().getItemType().isNumeric()) {
            if (!leftResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("double?"))) {
                leftQuery = "(CAST (" + leftQuery + " AS DOUBLE))";
            }
            resultType = BuiltinTypesCatalogue.doubleItem;
        } else if (leftResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("float?"))
                && rightResult.getResultingType().getItemType().isNumeric()) {
            if (!rightResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("float?"))) {
                rightQuery = "(CAST (" + rightQuery + " AS FLOAT))";
            }
            resultType = BuiltinTypesCatalogue.floatItem;
        } else if (rightResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("float?"))
                && leftResult.getResultingType().getItemType().isNumeric()) {
            if (!leftResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("float?"))) {
                leftQuery = "(CAST (" + leftQuery + " AS FLOAT))";
            }
            resultType = BuiltinTypesCatalogue.floatItem;
        } else if (leftResult.hasExactNumericOutput()
                || rightResult.hasExactNumericOutput()
                || leftResult.getResultingType().getArity() != Arity.One
                || rightResult.getResultingType().getArity() != Arity.One) {
            // Spark's fixed precision arithmetic can overflow or round exact JSONiq numbers.
            return NativeClauseContext.NoNativeQuery;
        } else if (leftResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("integer?"))
                && rightResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("integer?"))) {
            resultType = BuiltinTypesCatalogue.integerItem;
        } else if (leftResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("decimal?"))
                && rightResult.getResultingType().isSubtypeOf(SequenceType.createSequenceType("decimal?"))) {
            resultType = BuiltinTypesCatalogue.decimalItem;
        } else {
            return NativeClauseContext.NoNativeQuery;
        }

        SequenceType.Arity resultingArity = leftResult
                .getResultingType()
                .getArity()
                .multiplyWith(rightResult.getResultingType().getArity());

        if (resultingArity.equals(Arity.OneOrMore) || resultingArity.equals(Arity.ZeroOrMore)) {
            throw new UnexpectedTypeException(
                    " \"+\": operation not possible with parameters of type \""
                            + leftResult.getResultingType().getItemType()
                            + "\" and \""
                            + rightResult.getResultingType().getItemType()
                            + "\"",
                    getMetadata());
        }
        if (this.isMinus) {
            String resultingQuery = "( " + leftQuery + " - " + rightQuery + " )";
            return new NativeClauseContext(
                    nativeClauseContext, resultingQuery, new SequenceType(resultType, resultingArity));
        } else {
            String resultingQuery = "( " + leftQuery + " + " + rightQuery + " )";
            return new NativeClauseContext(
                    nativeClauseContext, resultingQuery, new SequenceType(resultType, resultingArity));
        }
    }
}
