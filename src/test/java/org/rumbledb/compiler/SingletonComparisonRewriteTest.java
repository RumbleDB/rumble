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

import java.net.URI;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.rumbledb.api.Rumble;
import org.rumbledb.bindings.ExternalBindings;
import org.rumbledb.config.CompilationConfiguration;
import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.context.Name;
import org.rumbledb.expressions.Expression;
import org.rumbledb.expressions.comparison.ComparisonExpression;
import org.rumbledb.expressions.comparison.ComparisonExpression.ComparisonOperator;
import org.rumbledb.expressions.postfix.FilterExpression;
import org.rumbledb.expressions.primary.FunctionCallExpression;
import org.rumbledb.types.SequenceType;

class SingletonComparisonRewriteTest {

    private static final URI QUERY_URI = URI.create("file:///singleton-comparison.xq");
    private static final RumbleConfiguration CONFIGURATION = RumbleConfiguration.defaultConfiguration();

    @Test
    void rewritesCountComparisonToValueComparison() {
        assertEquals(ComparisonOperator.VC_GT, comparisonOperator("count((1, 2)) > 1"));
    }

    @Test
    void rewritesTypedSingletonsOtherThanIntegers() {
        assertEquals(ComparisonOperator.VC_EQ, comparisonOperator("'left' = 'right'"));
    }

    @Test
    void rewritesOnceTheGeneralComparisonCastHasBeenInserted() {
        String query = "xs:untypedAtomic('12') > 2";
        assertEquals(ComparisonOperator.VC_GT, comparisonOperator(query));
        assertTrue(evaluate(query));
    }

    @Test
    void keepsGeneralComparisonWhenAnOperandCanStillBeUntyped() {
        String query =
                """
                    declare variable $value as xs:anyAtomicType external := xs:untypedAtomic('12');
                    $value > 2
                    """;
        assertEquals(ComparisonOperator.GC_GT, comparisonOperator(query));
        assertTrue(evaluate(query));
    }

    @Test
    void keepsFalseForAnEmptyOptionalOperand() {
        String query =
                """
                    declare variable $value as xs:integer? external := ();
                    $value > 1
                    """;
        assertOptionalValueComparison(query);
        assertFalse(evaluate(query));
    }

    @Test
    void testsBothSidesOfAnOptionalComparison() {
        String declarations = "declare variable $left as xs:integer? external := 3;\n"
                + "declare variable $right as xs:integer? external := %s;\n";
        String comparison = "$left > $right";
        String trueQuery = declarations.formatted("2") + comparison;
        assertOptionalValueComparison(trueQuery);
        assertTrue(evaluate(trueQuery));
        assertFalse(evaluate(declarations.formatted("4") + comparison));
        assertFalse(evaluate(declarations.formatted("()") + comparison));
    }

    @Test
    void keepsTheOptionalGeneralComparisonWhenAnOperandCanStillBeUntyped() {
        String query =
                """
                    declare variable $value as xs:anyAtomicType? external := xs:untypedAtomic('12');
                    $value > 2
                    """;
        assertInstanceOf(FilterExpression.class, compile(query));
        assertTrue(evaluate(query));
    }

    private static void assertOptionalValueComparison(String query) {
        var booleanCall = assertInstanceOf(FunctionCallExpression.class, compile(query));
        assertEquals(Name.createVariableInDefaultBuiltinFunctionNamespace("boolean"), booleanCall.getFunctionName());
        var comparison = assertInstanceOf(
                ComparisonExpression.class, booleanCall.getArguments().get(0));
        assertEquals(ComparisonOperator.VC_GT, comparison.getComparisonOperator());
        assertEquals(
                SequenceType.Arity.OneOrZero, comparison.getStaticSequenceType().getArity());
    }

    private static ComparisonOperator comparisonOperator(String query) {
        return assertInstanceOf(ComparisonExpression.class, compile(query)).getComparisonOperator();
    }

    private static Expression compile(String query) {
        return CompilationPipeline.compileMainModule(
                        query, QUERY_URI, new CompilationConfiguration(CONFIGURATION), ExternalBindings.empty())
                .getExpression();
    }

    private static boolean evaluate(String query) {
        return new Rumble(CONFIGURATION)
                .runQuery(query, QUERY_URI)
                .getAsList()
                .get(0)
                .getBooleanValue();
    }
}
