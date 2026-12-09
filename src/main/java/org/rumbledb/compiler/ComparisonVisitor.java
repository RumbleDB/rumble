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
package org.rumbledb.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.rumbledb.context.Name;
import org.rumbledb.context.StaticContext;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.expressions.CommaExpression;
import org.rumbledb.expressions.ExecutionMode;
import org.rumbledb.expressions.Expression;
import org.rumbledb.expressions.Node;
import org.rumbledb.expressions.comparison.ComparisonExpression;
import org.rumbledb.expressions.comparison.ComparisonExpression.ComparisonOperator;
import org.rumbledb.expressions.flowr.Clause;
import org.rumbledb.expressions.flowr.FlworExpression;
import org.rumbledb.expressions.flowr.ForClause;
import org.rumbledb.expressions.flowr.ReturnClause;
import org.rumbledb.expressions.flowr.WhereClause;
import org.rumbledb.expressions.miscellaneous.RangeExpression;
import org.rumbledb.expressions.postfix.FilterExpression;
import org.rumbledb.expressions.primary.BooleanLiteralExpression;
import org.rumbledb.expressions.primary.FunctionCallExpression;
import org.rumbledb.expressions.primary.IntegerLiteralExpression;
import org.rumbledb.expressions.primary.StringLiteralExpression;
import org.rumbledb.expressions.primary.VariableReferenceExpression;
import org.rumbledb.expressions.typing.CastExpression;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.ItemType;
import org.rumbledb.types.SequenceType;
import org.rumbledb.types.TypeAtomization;

public class ComparisonVisitor extends CloneVisitor {
    /**
     * Retain this shape before the general-comparison rewrite turns it into an exists/FLWOR join.
     * Runtime compilation uses IntegerRangeComparisonIterator to inspect only the endpoints.
     * Restrict this to integer singletons: floating-point promotion and multi-item operands
     * need the ordinary general-comparison semantics.
     */
    static boolean isIntegerRangeComparison(
            Expression left, Expression right, ComparisonExpression.ComparisonOperator operator) {
        if (operator.isValueComparison()) {
            return false;
        }
        Expression scalar = right instanceof RangeExpression ? left : left instanceof RangeExpression ? right : null;
        return scalar != null
                && scalar.getStaticSequenceType().getArity() == SequenceType.Arity.One
                && scalar.getStaticSequenceType().getItemType().isSubtypeOf(BuiltinTypesCatalogue.integerItem);
    }

    @Override
    public Node visitComparisonExpr(ComparisonExpression expression, Node argument) {
        Expression leftChild = (Expression) visit(expression.getChildren().get(0), argument);
        Expression rightChild = (Expression) visit(expression.getChildren().get(1), argument);

        // Normalize xs:untypedAtomic for general comparisons at the expression level by inserting
        // explicit cast expressions based on the other operand’s static type. This ensures that
        // ComparisonIterator can remain simple and only implement the value-comparison
        // “untyped as string” rule.
        if (!expression.getComparisonOperator().isValueComparison()) {
            // A singleton node can atomize to a sequence. Select the rewrite using
            // atomic-value cardinality, not the number of source nodes.
            leftChild = atomizeIfNeeded(leftChild);
            rightChild = atomizeIfNeeded(rightChild);
            Expression[] normalized = normalizeUntypedForGeneralComparison(
                    leftChild, rightChild, expression.getStaticContext(), expression.getMetadata());
            leftChild = normalized[0];
            rightChild = normalized[1];
        }

        // Keep value comparisons and endpoint-comparable integer ranges intact.
        if (expression.getComparisonOperator().isValueComparison()
                || isIntegerRangeComparison(leftChild, rightChild, expression.getComparisonOperator())) {
            ComparisonExpression result = new ComparisonExpression(
                    leftChild, rightChild, expression.getComparisonOperator(), expression.getMetadata());
            result.setStaticSequenceType(expression.getStaticSequenceType());
            result.setStaticContext(expression.getStaticContext());
            return result;
        }
        // A singleton pair needs no sequence rewrite.
        if (leftChild.getStaticSequenceType().getArity() == SequenceType.Arity.One
                && rightChild.getStaticSequenceType().getArity() == SequenceType.Arity.One) {
            ComparisonOperator operator = expression.getComparisonOperator();
            // A value comparison would apply different casts if an operand can still be untyped.
            if (isKnownTypedAtomic(leftChild) && isKnownTypedAtomic(rightChild)) {
                operator = operator.getCorrespondingValueComparison();
            }
            ComparisonExpression result =
                    new ComparisonExpression(leftChild, rightChild, operator, expression.getMetadata());
            result.setStaticSequenceType(expression.getStaticSequenceType());
            result.setStaticContext(expression.getStaticContext());
            return result;
        }
        // if left or right are a sequence, use FLWOR
        if (SequenceType.Arity.OneOrMore.isSubtypeOf(
                        leftChild.getStaticSequenceType().getArity())
                || SequenceType.Arity.OneOrMore.isSubtypeOf(
                        rightChild.getStaticSequenceType().getArity())) {

            leftChild = atomizeIfNeeded(leftChild);
            rightChild = atomizeIfNeeded(rightChild);

            Name variableNameLeft = Name.TEMP_VAR1;
            Name variableNameRight = Name.TEMP_VAR2;

            StaticContext leftContext = new StaticContext(expression.getStaticContext());
            leftContext.addVariable(variableNameLeft, leftChild.getStaticSequenceType(), expression.getMetadata());
            Clause firstClause = new ForClause(
                    variableNameLeft,
                    false,
                    leftChild.getStaticSequenceType(),
                    null,
                    leftChild,
                    expression.getMetadata());
            firstClause.setStaticContext(leftContext);
            StaticContext rightContext = new StaticContext(leftContext);
            rightContext.addVariable(variableNameRight, rightChild.getStaticSequenceType(), expression.getMetadata());
            Clause secondClause = new ForClause(
                    variableNameRight,
                    false,
                    rightChild.getStaticSequenceType(),
                    null,
                    rightChild,
                    expression.getMetadata());
            secondClause.setStaticContext(rightContext);
            firstClause.chainWith(secondClause);
            Expression leftReference = new VariableReferenceExpression(variableNameLeft, expression.getMetadata());
            leftReference.setStaticSequenceType(
                    new SequenceType(leftChild.getStaticSequenceType().getItemType(), SequenceType.Arity.One));
            leftReference.setStaticContext(rightContext);
            Expression rightReference = new VariableReferenceExpression(variableNameRight, expression.getMetadata());
            rightReference.setStaticSequenceType(
                    new SequenceType(rightChild.getStaticSequenceType().getItemType(), SequenceType.Arity.One));
            rightReference.setStaticContext(rightContext);
            // Normalize each atomic pair after iteration, so casts retain the query's
            // namespace context without accepting a sequence as their operand.
            Expression[] normalizedPair = normalizeUntypedForGeneralComparison(
                    leftReference, rightReference, rightContext, expression.getMetadata());
            Expression valueComparison = new ComparisonExpression(
                    normalizedPair[0], normalizedPair[1], expression.getComparisonOperator(), expression.getMetadata());
            valueComparison.setStaticContext(rightContext);
            valueComparison.setStaticSequenceType(
                    new SequenceType(BuiltinTypesCatalogue.booleanItem, SequenceType.Arity.One));
            WhereClause whereClause = new WhereClause(valueComparison, expression.getMetadata());
            whereClause.setStaticContext(rightContext);
            secondClause.chainWith(whereClause);
            // This literal is part of the generated FLWOR expression. It must retain
            // the source comparison's location so runtime-context construction (and
            // any resulting error) has valid metadata.
            Expression stringLiteralExpression = new StringLiteralExpression("", expression.getMetadata());
            stringLiteralExpression.setStaticContext(rightContext);
            stringLiteralExpression.setStaticSequenceType(
                    new SequenceType(BuiltinTypesCatalogue.stringItem, SequenceType.Arity.One));
            ReturnClause returnClause = new ReturnClause(stringLiteralExpression, expression.getMetadata());
            returnClause.setStaticContext(rightContext);
            whereClause.chainWith(returnClause);
            Expression flworExpression = new FlworExpression(returnClause, expression.getMetadata());
            flworExpression.setStaticSequenceType(
                    new SequenceType(BuiltinTypesCatalogue.stringItem, SequenceType.Arity.ZeroOrMore));
            flworExpression.setStaticContext(expression.getStaticContext());
            FunctionCallExpression functionCallExpression = new FunctionCallExpression(
                    Name.createVariableInDefaultFunctionNamespace("exists"),
                    Collections.singletonList(flworExpression),
                    expression.getMetadata());
            functionCallExpression.setStaticSequenceType(
                    new SequenceType(BuiltinTypesCatalogue.booleanItem, SequenceType.Arity.One));
            functionCallExpression.setStaticContext(expression.getStaticContext());
            return functionCallExpression;
        }
        if (leftChild.getStaticSequenceType().getArity().isSubtypeOf(SequenceType.Arity.OneOrZero)
                && rightChild.getStaticSequenceType().getArity().isSubtypeOf(SequenceType.Arity.OneOrZero)
                && isKnownTypedAtomic(leftChild)
                && isKnownTypedAtomic(rightChild)) {
            ComparisonExpression valueComparison = new ComparisonExpression(
                    leftChild,
                    rightChild,
                    expression.getComparisonOperator().getCorrespondingValueComparison(),
                    expression.getMetadata());
            valueComparison.setStaticSequenceType(
                    new SequenceType(BuiltinTypesCatalogue.booleanItem, SequenceType.Arity.OneOrZero));
            valueComparison.setStaticContext(expression.getStaticContext());

            // General comparisons return false when an operand is empty.
            FunctionCallExpression result = new FunctionCallExpression(
                    Name.createVariableInDefaultBuiltinFunctionNamespace("boolean"),
                    Collections.singletonList(valueComparison),
                    expression.getMetadata());
            result.setStaticSequenceType(expression.getStaticSequenceType());
            result.setStaticContext(expression.getStaticContext());
            return result;
        }
        // otherwise, use ([left op right, false][[1]])
        ComparisonExpression comparisonExpression = new ComparisonExpression(
                leftChild, rightChild, expression.getComparisonOperator(), expression.getMetadata());
        comparisonExpression.setStaticSequenceType(expression.getStaticSequenceType());
        comparisonExpression.setStaticContext(expression.getStaticContext());
        BooleanLiteralExpression booleanExpression = new BooleanLiteralExpression(false, expression.getMetadata());
        booleanExpression.setStaticSequenceType(
                new SequenceType(BuiltinTypesCatalogue.booleanItem, SequenceType.Arity.One));
        booleanExpression.setStaticContext(expression.getStaticContext());

        List<Expression> commaExpressions = new ArrayList<>();
        commaExpressions.add(comparisonExpression);
        commaExpressions.add(booleanExpression);
        CommaExpression commaExpression = new CommaExpression(commaExpressions, expression.getMetadata());
        commaExpression.setStaticSequenceType(
                new SequenceType(BuiltinTypesCatalogue.booleanItem, SequenceType.Arity.OneOrMore));
        commaExpression.setStaticContext(expression.getStaticContext());

        Expression integerLiteralExpression = new IntegerLiteralExpression("1", expression.getMetadata());
        integerLiteralExpression.setStaticSequenceType(SequenceType.createSequenceType("integer"));
        integerLiteralExpression.setStaticContext(expression.getStaticContext());
        FilterExpression result =
                new FilterExpression(commaExpression, integerLiteralExpression, expression.getMetadata());
        result.setStaticSequenceType(new SequenceType(BuiltinTypesCatalogue.booleanItem, SequenceType.Arity.One));
        result.setStaticContext(expression.getStaticContext());
        return result;
    }

    private static boolean isKnownTypedAtomic(Expression operand) {
        ItemType type = operand.getStaticSequenceType().getItemType();
        return type.isSubtypeOf(BuiltinTypesCatalogue.atomicItem)
                && !type.mayOverlapWith(BuiltinTypesCatalogue.untypedAtomicItem);
    }

    private static Expression atomizeIfNeeded(Expression child) {
        if (!child.getStaticSequenceType().getItemType().isSubtypeOf(BuiltinTypesCatalogue.atomicItem)) {
            SequenceType type = TypeAtomization.inferType(child.getStaticSequenceType());
            ExecutionMode mode = child.getHighestExecutionMode();
            StaticContext staticContext = child.getStaticContext();
            child = new FunctionCallExpression(
                    Name.createVariableInDefaultBuiltinFunctionNamespace("data"),
                    Collections.singletonList(child),
                    child.getMetadata());
            child.setStaticSequenceType(type);
            child.setHighestExecutionMode(mode);
            child.setStaticContext(staticContext);
        }
        return child;
    }

    /**
     * Implements the XQuery/XPath 3.1 §3.7.2 rules for general comparisons involving xs:untypedAtomic
     * at the expression level using explicit cast expressions:
     *
     * <ul>
     * <li>Both operands untypedAtomic → both cast to xs:string.</li>
     * <li>One operand untypedAtomic, other atomic T:</li>
     * <li>If T is numeric → cast untyped to xs:double.</li>
     * <li>If T is xs:yearMonthDuration or xs:dayTimeDuration → cast untyped to that duration type.</li>
     * <li>Otherwise → cast untyped to the primitive base type of T.</li>
     * </ul>
     *
     * The method is purely static-type driven; if static types are insufficiently precise or if
     * operands are not atomic, the original expressions are returned unchanged.
     */
    private Expression[] normalizeUntypedForGeneralComparison(
            Expression left, Expression right, StaticContext context, ExceptionMetadata metadata) {
        SequenceType leftType = left.getStaticSequenceType();
        SequenceType rightType = right.getStaticSequenceType();
        // Casts operate on at most one value. Keep sequence cardinalities intact so the
        // general-comparison rewrite can compare individual pairs, casting at runtime.
        if (leftType == null
                || rightType == null
                || !leftType.getArity().isSubtypeOf(SequenceType.Arity.OneOrZero)
                || !rightType.getArity().isSubtypeOf(SequenceType.Arity.OneOrZero)) {
            return new Expression[] {left, right};
        }
        ItemType leftItemType = leftType.getItemType();
        ItemType rightItemType = rightType.getItemType();
        if (leftItemType == null || rightItemType == null) {
            return new Expression[] {left, right};
        }

        boolean leftIsUntyped = leftItemType.isSubtypeOf(BuiltinTypesCatalogue.untypedAtomicItem);
        boolean rightIsUntyped = rightItemType.isSubtypeOf(BuiltinTypesCatalogue.untypedAtomicItem);

        if (!leftIsUntyped && !rightIsUntyped) {
            return new Expression[] {left, right};
        }

        // Both operands statically untyped → cast both to xs:string
        if (leftIsUntyped && rightIsUntyped) {
            SequenceType stringType = new SequenceType(BuiltinTypesCatalogue.stringItem, SequenceType.Arity.OneOrZero);
            Expression castLeft = buildCastExpression(left, stringType, context, metadata);
            Expression castRight = buildCastExpression(right, stringType, context, metadata);
            return new Expression[] {castLeft, castRight};
        }

        // Exactly one operand is untypedAtomic: cast it based on the other operand's primitive type
        boolean untypedOnLeft = leftIsUntyped;
        Expression untypedExpr = untypedOnLeft ? left : right;
        SequenceType untypedSeqType = untypedOnLeft ? leftType : rightType;
        ItemType otherItemType = untypedOnLeft ? rightItemType : leftItemType;

        if (!otherItemType.isAtomicItemType() || otherItemType.equals(BuiltinTypesCatalogue.atomicItem)) {
            // Without a known atomic type on the other side, leave the comparison to runtime.
            return new Expression[] {left, right};
        }

        ItemType primitiveOther = otherItemType.isPrimitive() ? otherItemType : otherItemType.getPrimitiveType();

        ItemType castTargetItemType;
        if (primitiveOther.isNumeric()) {
            castTargetItemType = BuiltinTypesCatalogue.doubleItem;
        } else if (primitiveOther.equals(BuiltinTypesCatalogue.yearMonthDurationItem)) {
            castTargetItemType = BuiltinTypesCatalogue.yearMonthDurationItem;
        } else if (primitiveOther.equals(BuiltinTypesCatalogue.dayTimeDurationItem)) {
            castTargetItemType = BuiltinTypesCatalogue.dayTimeDurationItem;
        } else {
            castTargetItemType = primitiveOther;
        }

        SequenceType.Arity untypedArity = untypedSeqType.getArity();
        SequenceType castSequenceType = new SequenceType(
                castTargetItemType,
                untypedArity == SequenceType.Arity.One ? SequenceType.Arity.One : SequenceType.Arity.OneOrZero);
        Expression castUntyped = buildCastExpression(untypedExpr, castSequenceType, context, metadata);

        if (untypedOnLeft) {
            return new Expression[] {castUntyped, right};
        } else {
            return new Expression[] {left, castUntyped};
        }
    }

    private Expression buildCastExpression(
            Expression operand, SequenceType targetType, StaticContext context, ExceptionMetadata metadata) {
        CastExpression castExpression = new CastExpression(operand, targetType, metadata);
        castExpression.setStaticContext(context);
        castExpression.setStaticSequenceType(targetType);
        return castExpression;
    }
}
