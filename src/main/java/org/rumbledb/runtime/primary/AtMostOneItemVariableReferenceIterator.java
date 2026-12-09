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

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.expressions.flowr.FLWOR_CLAUSES;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.flwor.FlworDataFrameUtils;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

public class AtMostOneItemVariableReferenceIterator extends AbstractAtMostOneItemRuntimePlan
        implements NativeQueryRuntimePlan {

    private static final long serialVersionUID = 1L;
    private Name variableName;

    public AtMostOneItemVariableReferenceIterator(Name variableName, RuntimeStaticContext staticContext) {
        super(List.of(), staticContext);
        this.variableName = variableName;
    }

    public Name getVariableName() {
        return this.variableName;
    }

    public Map<Name, DynamicContext.VariableDependency> getVariableDependencies() {
        Map<Name, DynamicContext.VariableDependency> result = new TreeMap<>();
        result.put(this.variableName, DynamicContext.VariableDependency.FULL);
        return result;
    }

    @Override
    public NativeClauseContext generateNativeQuery(NativeClauseContext context) {
        Name name = context.getVariable(this.variableName);
        if (!(context.getSchema() instanceof StructType schema)
                || name.equals(Name.CONTEXT_ITEM)
                || !FlworDataFrameUtils.hasColumnForVariable(schema, name)
                || !FlworDataFrameUtils.isVariableAvailableAsNativeItem(schema, name)) {
            return NativeClauseContext.NoNativeQuery;
        }
        StructField field = schema.apply(name.getLocalName());
        // A struct supplies the schema that nested field lookups need for native translation.
        SequenceType.Arity arity;
        if (field.dataType() instanceof StructType) {
            arity = SequenceType.Arity.OneOrZero;
        } else {
            // Parquet can keep a column nullable even when the JSONiq binding has exactly one item.
            SequenceType staticType = getRuntimeStaticContext().getStaticType();
            if (context.getClauseType() != FLWOR_CLAUSES.LET
                    || !field.dataType().equals(DataTypes.FloatType)
                    || staticType == null
                    || staticType.getArity() != SequenceType.Arity.One
                    || !staticType.getItemType().equals(BuiltinTypesCatalogue.floatItem)) {
                return NativeClauseContext.NoNativeQuery;
            }
            arity = SequenceType.Arity.One;
        }
        return VariableReferenceIterator.generateNativeColumn(
                context, field, arity, getConfiguration().runtime().escapeBackticks());
    }

    @Override
    public Item evaluateAtMostOne(DynamicContext context) {
        List<Item> items = context.getVariableValues().getLocalVariableValue(this.variableName, getMetadata());
        if (items.isEmpty()) {
            return null;
        }
        return items.get(0);
    }
}
