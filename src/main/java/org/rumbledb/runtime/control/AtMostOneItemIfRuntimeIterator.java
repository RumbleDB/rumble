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
package org.rumbledb.runtime.control;

import java.io.Serial;
import java.util.Arrays;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.EffectiveBooleanValue;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

public class AtMostOneItemIfRuntimeIterator extends AbstractAtMostOneItemRuntimePlan implements NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    public AtMostOneItemIfRuntimeIterator(
            ItemRuntimePlan condition,
            ItemRuntimePlan branch,
            ItemRuntimePlan elseBranch,
            RuntimeStaticContext staticContext) {
        super(Arrays.asList(condition, branch, elseBranch), staticContext);
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext dynamicContext) {
        ItemRuntimePlan condition = this.getChild(0);
        boolean effectiveBooleanValue = EffectiveBooleanValue.evaluate(condition, dynamicContext);

        if (effectiveBooleanValue) {
            return this.getChild(1).materializeFirstOrNull(dynamicContext);
        } else {
            return this.getChild(2).materializeFirstOrNull(dynamicContext);
        }
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext nativeClauseContext) {
        NativeClauseContext conditionResult = NativeQueryRuntimePlan.generate(this.getChild(0), nativeClauseContext);
        if (conditionResult == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        NativeClauseContext thenResult =
                NativeQueryRuntimePlan.generate(this.getChild(1), new NativeClauseContext(conditionResult, null, null));
        if (thenResult == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        NativeClauseContext elseResult =
                NativeQueryRuntimePlan.generate(this.getChild(2), new NativeClauseContext(thenResult, null, null));
        if (elseResult == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!conditionResult.getResultingType().getItemType().equals(BuiltinTypesCatalogue.booleanItem)) {
            return NativeClauseContext.NoNativeQuery;
        }
        // Spark may coerce exact numeric branches to a common type and lose precision.
        if (thenResult.hasExactNumericOutput() || elseResult.hasExactNumericOutput()) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!thenResult.getResultingType().getItemType().isSubtypeOf(BuiltinTypesCatalogue.numericItem)) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!elseResult.getResultingType().getItemType().isSubtypeOf(BuiltinTypesCatalogue.numericItem)) {
            return NativeClauseContext.NoNativeQuery;
        }
        String resultingQuery = "( "
                + "IF( "
                + conditionResult.getResultingQuery()
                + ", "
                + thenResult.getResultingQuery()
                + ", "
                + elseResult.getResultingQuery()
                + " ) )";
        SequenceType.Arity resultingArity = (thenResult.getResultingType().getArity() == SequenceType.Arity.One
                        && elseResult.getResultingType().getArity() == SequenceType.Arity.One)
                ? SequenceType.Arity.One
                : SequenceType.Arity.OneOrZero;
        return new NativeClauseContext(
                elseResult,
                resultingQuery,
                new SequenceType(
                        thenResult
                                .getResultingType()
                                .getItemType()
                                .findLeastCommonSuperTypeWith(
                                        elseResult.getResultingType().getItemType()),
                        resultingArity));
    }
}
