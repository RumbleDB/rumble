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
import java.util.Set;
import java.util.TreeMap;

import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.Name;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.runtime.AbstractAtMostOneItemRuntimePlan;
import org.rumbledb.runtime.flwor.FlworDataFrameUtils;
import org.rumbledb.runtime.flwor.NativeClauseContext;
import org.rumbledb.runtime.plan.NativeQueryRuntimePlan;
import org.rumbledb.types.SequenceType;

public class AtMostOneItemVariableReferenceIterator extends AbstractAtMostOneItemRuntimePlan
        implements NativeQueryRuntimePlan {

    private static final long serialVersionUID = 1L;

    // Exact numeric types require native arithmetic to handle overflow and precision.
    private static final Set<DataType> NATIVE_SCALAR_TYPES =
            Set.of(DataTypes.FloatType, DataTypes.DoubleType, DataTypes.StringType, DataTypes.BooleanType);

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
        if (!(context.getSchema() instanceof StructType schema)) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (name.equals(Name.CONTEXT_ITEM)) {
            return NativeClauseContext.NoNativeQuery;
        }
        if (!FlworDataFrameUtils.hasColumnForVariable(schema, name)) {
            if (!name.equals(this.variableName)) {
                return NativeClauseContext.NoNativeQuery;
            }
            DynamicContext dynamicContext = context.getContext();
            if (dynamicContext == null) {
                return NativeClauseContext.NoNativeQuery;
            }
            List<Item> items = dynamicContext.getVariableValues().getLocalBinding(this.variableName);
            if (items == null || items.size() != 1) {
                return NativeClauseContext.NoNativeQuery;
            }
            Item item = items.get(0);
            // FloatItem emits a typed SQL literal and declines values without a supported literal.
            if (item == null || !item.isFloat()) {
                return NativeClauseContext.NoNativeQuery;
            }
            return item.generateNativeQuery(context);
        }
        if (!FlworDataFrameUtils.isVariableAvailableAsNativeItem(schema, name)) {
            return NativeClauseContext.NoNativeQuery;
        }

        StructField field = schema.apply(name.getLocalName());
        DataType fieldType = field.dataType();
        if (!(fieldType instanceof StructType) && !NATIVE_SCALAR_TYPES.contains(fieldType)) {
            return NativeClauseContext.NoNativeQuery;
        }

        SequenceType staticType = getRuntimeStaticContext().getStaticType();
        SequenceType.Arity arity = staticType != null && staticType.getArity() == SequenceType.Arity.One
                ? SequenceType.Arity.One
                : SequenceType.Arity.OneOrZero;
        SequenceType resultingType = new SequenceType(context.getNativeColumnItemType(this.variableName, field), arity);
        return VariableReferenceIterator.generateNativeColumn(
                context, field, resultingType, getConfiguration().runtime().escapeBackticks());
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
