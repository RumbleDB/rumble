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
package org.rumbledb.runtime.functions.booleans;

import java.io.Serial;
import java.util.List;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.EffectiveBooleanValue;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

public class BooleanFunctionIterator extends AbstractAtMostOneItemRuntimePlan implements NativeQueryRuntimePlan {

    @Serial
    private static final long serialVersionUID = 1L;

    public BooleanFunctionIterator(List<ItemRuntimePlan> arguments, RuntimeStaticContext staticContext) {
        super(arguments, staticContext);
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext context) {
        ItemRuntimePlan iterator = this.getChild(0);
        boolean effectiveBooleanValue = EffectiveBooleanValue.evaluate(iterator, context);
        return ItemFactory.getInstance().createBooleanItem(effectiveBooleanValue);
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext context) {
        NativeClauseContext argument = NativeQueryRuntimePlan.generate(this.getChild(0), context);
        if (argument == NativeClauseContext.NoNativeQuery) {
            return NativeClauseContext.NoNativeQuery;
        }
        SequenceType type = argument.getResultingType();
        if (type == null || !type.isSubtypeOf(SequenceType.createSequenceType("boolean?"))) {
            return NativeClauseContext.NoNativeQuery;
        }
        return new NativeClauseContext(
                argument,
                "COALESCE(" + argument.getResultingQuery() + ", FALSE)",
                new SequenceType(BuiltinTypesCatalogue.booleanItem));
    }
}
