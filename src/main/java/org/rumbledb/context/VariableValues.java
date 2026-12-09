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
package org.rumbledb.context;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serial;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.spark.api.java.JavaRDD;

import org.rumbledb.api.Item;
import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.errorcodes.ErrorCode;
import org.rumbledb.exceptions.*;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.items.structured.HomogeneousItemDataFrame;
import org.rumbledb.runtime.flwor.tuple.FlworTuple;
import org.rumbledb.runtime.plan.RuntimePlanConversions;

public class VariableValues implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final Set<Name> FOCUS_VARIABLES =
            Set.of(Name.CONTEXT_ITEM, Name.CONTEXT_POSITION, Name.CONTEXT_COUNT);

    private final Map<Name, List<Item>> localVariableValues;
    private final Map<Name, Item> localVariableCounts;
    private final Map<Name, JavaRDD<Item>> rddVariableValues;
    private final Map<Name, HomogeneousItemDataFrame> dataFrameVariableValues;
    private transient boolean nestedQuery;
    private final VariableValues parent;
    private final RumbleConfiguration configuration;
    private boolean focusBoundary;

    public VariableValues(RumbleConfiguration configuration) {
        this.parent = null;
        this.localVariableCounts = new HashMap<>();
        this.localVariableValues = new HashMap<>();
        this.rddVariableValues = new HashMap<>();
        this.dataFrameVariableValues = new HashMap<>();
        this.nestedQuery = false;
        this.configuration = configuration;
    }

    public VariableValues(VariableValues parent) {
        if (parent == null) {
            throw new OurBadException("Variable values defined with null parent");
        }
        this.parent = parent;
        this.localVariableCounts = new HashMap<>();
        this.localVariableValues = new HashMap<>();
        this.rddVariableValues = new HashMap<>();
        this.dataFrameVariableValues = new HashMap<>();
        this.nestedQuery = false;
        this.configuration = parent.configuration;
    }

    public VariableValues(
            VariableValues parent,
            Map<Name, List<Item>> localVariableValues,
            Map<Name, JavaRDD<Item>> rddVariableValues,
            Map<Name, HomogeneousItemDataFrame> dataFrameVariableValues,
            GlobalVariables globalVariables) {
        if (parent == null) {
            throw new OurBadException("Variable values defined with null parent");
        }
        this.parent = parent;
        this.localVariableCounts = new HashMap<>();
        this.localVariableValues = localVariableValues;
        this.rddVariableValues = rddVariableValues;
        this.dataFrameVariableValues = dataFrameVariableValues;
        removeGlobalVariablesFromCopiedValues(globalVariables);
        this.nestedQuery = false;
        this.configuration = parent.configuration;
    }

    private void removeGlobalVariablesFromCopiedValues(GlobalVariables globalVariables) {
        globalVariables.getGlobalVariables().forEach(globalVariable -> {
            if (containsLocally(this, globalVariable)) {
                removeVariable(globalVariable);
            }
        });
    }

    public void setBindingsFromTuple(FlworTuple tuple, ExceptionMetadata metadata) {
        for (Name key : tuple.getLocalKeys()) {
            this.addVariableValue(key, tuple.getLocalValue(key, metadata));
        }
        for (Name key : tuple.getRDDKeys()) {
            this.addVariableValue(key, tuple.getRDDValue(key, metadata));
        }
        for (Name key : tuple.getDataFrameKeys()) {
            this.addVariableValue(key, tuple.getDataFrameValue(key, metadata));
        }
    }

    /** Captures visible bindings, allowing inner scopes to shadow outer bindings of any representation. */
    public void populateClosure(
            Map<Name, List<Item>> local, Map<Name, JavaRDD<Item>> rdd, Map<Name, HomogeneousItemDataFrame> dataFrames) {
        if (this.parent != null) {
            this.parent.populateClosure(local, rdd, dataFrames);
        }
        if (this.focusBoundary) {
            FOCUS_VARIABLES.forEach(name -> {
                local.remove(name);
                rdd.remove(name);
                dataFrames.remove(name);
            });
        }
        new LinkedHashMap<>(this.localVariableValues).forEach((name, value) -> {
            // Module variables are read through the function's module context. Capturing them would
            // evaluate unrelated initializers, including the initializer creating this function.
            if (this.parent == null && !FOCUS_VARIABLES.contains(name)) return;
            rdd.remove(name);
            dataFrames.remove(name);
            local.put(name, value == null ? null : new ArrayList<>(value));
        });
        this.rddVariableValues.forEach((name, value) -> {
            local.remove(name);
            dataFrames.remove(name);
            rdd.put(name, value);
        });
        this.dataFrameVariableValues.forEach((name, value) -> {
            local.remove(name);
            rdd.remove(name);
            dataFrames.put(name, value);
        });
    }

    public Set<Name> getLocalVariableNames() {
        return this.localVariableValues.keySet();
    }

    public Set<Name> getRDDVariableNames() {
        return this.rddVariableValues.keySet();
    }

    public Set<Name> getDataFrameVariableNames() {
        return this.dataFrameVariableValues.keySet();
    }

    public boolean contains(Name varName) {
        boolean localContains = this.localVariableValues.containsKey(varName)
                || this.rddVariableValues.containsKey(varName)
                || this.dataFrameVariableValues.containsKey(varName);
        if (localContains) {
            return true;
        }
        if (canInherit(varName)) {
            return this.parent.contains(varName);
        }
        return false;
    }

    public boolean isRDD(Name varName, ExceptionMetadata metadata) {
        if (!contains(varName)) {
            throw new OurBadException("Runtime error retrieving variable " + varName + " value.", metadata);
        }
        return this.rddVariableValues.containsKey(varName) || this.dataFrameVariableValues.containsKey(varName);
    }

    public boolean isDataFrame(Name varName, ExceptionMetadata metadata) {
        if (!contains(varName)) {
            throw new OurBadException("Runtime error retrieving variable " + varName + " value.", metadata);
        }
        return this.dataFrameVariableValues.containsKey(varName);
    }

    public void addVariableValue(Name varName, List<Item> value) {
        this.localVariableValues.put(varName, value);
    }

    public void addVariableValue(Name varName, JavaRDD<Item> value) {
        this.rddVariableValues.put(varName, value);
    }

    public void addVariableValue(Name varName, HomogeneousItemDataFrame value) {
        this.dataFrameVariableValues.put(varName, value);
    }

    public void addVariableCount(Name varName, Item count) {
        this.localVariableCounts.put(varName, count);
    }

    /**
     * Returns the item in a locally bound singleton, or null if no such binding is visible.
     * Distributed and count-only bindings shadow outer bindings without being evaluated.
     */
    public Item getLocalSingleton(Name name) {
        List<Item> value = this.localVariableValues.get(name);
        if (value != null) {
            return value.size() == 1 ? value.get(0) : null;
        }
        if (this.localVariableValues.containsKey(name)
                || this.rddVariableValues.containsKey(name)
                || this.dataFrameVariableValues.containsKey(name)
                || this.localVariableCounts.containsKey(name)) {
            return null;
        }
        return canInherit(name) ? this.parent.getLocalSingleton(name) : null;
    }

    public List<Item> getLocalVariableValue(Name varName, ExceptionMetadata metadata) {
        List<Item> localValue = this.localVariableValues.get(varName);
        if (localValue != null) {
            return localValue;
        }
        if (this.localVariableValues.containsKey(varName)) {
            // Referencing an uninitialized local variable is illegal
            throw new RumbleException("Runtime error retrieving variable " + varName + " value", metadata);
        }

        if (this.rddVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            JavaRDD<Item> rdd = this.getRDDVariableValue(varName, metadata);
            return RuntimePlanConversions.collectRDDWithLimit(
                    rdd, this.configuration.runtime().materializationCap(), metadata);
        }

        if (this.dataFrameVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            HomogeneousItemDataFrame df = this.getDataFrameVariableValue(varName, metadata);
            return RuntimePlanConversions.collectRDDWithLimit(
                    df.toRDD(metadata), this.configuration.runtime().materializationCap(), metadata);
        }

        if (canInherit(varName)) {
            return this.parent.getLocalVariableValue(varName, metadata);
        }

        if (this.localVariableCounts.containsKey(varName)) {
            throw new OurBadException(
                    "Runtime error retrieving variable " + varName + " value: only count available.", metadata);
        }

        if (FOCUS_VARIABLES.contains(varName)) {
            throw new AbsentPartOfDynamicContextException(
                    "\"" + varName + "\" accessed, but the context item is absent", metadata);
        }

        throw new RumbleException(
                "Runtime error retrieving variable " + varName + " value",
                ErrorCode.UndeclaredVariableErrorCode,
                metadata);
    }

    public JavaRDD<Item> getRDDVariableValue(Name varName, ExceptionMetadata metadata) {
        if (this.rddVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            return this.rddVariableValues.get(varName);
        }

        if (this.dataFrameVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            HomogeneousItemDataFrame df = this.dataFrameVariableValues.get(varName);
            return df.toRDD(metadata);
        }

        if (canInherit(varName)) {
            return this.parent.getRDDVariableValue(varName, metadata);
        }

        throw new OurBadException("Runtime error retrieving variable " + varName + " value", metadata);
    }

    public HomogeneousItemDataFrame getDataFrameVariableValue(Name varName, ExceptionMetadata metadata) {
        if (this.dataFrameVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            return this.dataFrameVariableValues.get(varName);
        }

        if (canInherit(varName)) {
            return this.parent.getDataFrameVariableValue(varName, metadata);
        }

        throw new OurBadException("Runtime error retrieving variable " + varName + " value", metadata);
    }

    public Item getVariableCount(Name varName, ExceptionMetadata metadata) {
        if (this.localVariableCounts.containsKey(varName)) {
            return this.localVariableCounts.get(varName);
        }
        if (this.dataFrameVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            return ItemFactory.getInstance()
                    .createLongItem(this.dataFrameVariableValues.get(varName).count());
        }
        if (this.rddVariableValues.containsKey(varName)) {
            if (this.nestedQuery) {
                throw new JobWithinAJobException(metadata);
            }
            return ItemFactory.getInstance()
                    .createLongItem(this.rddVariableValues.get(varName).count());
        }
        if (this.localVariableValues.containsKey(varName)) {
            return ItemFactory.getInstance()
                    .createIntItem(this.localVariableValues.get(varName).size());
        }
        if (canInherit(varName)) {
            return this.parent.getVariableCount(varName, metadata);
        }
        throw new OurBadException("Runtime error retrieving variable " + varName + " value");
    }

    public void removeVariable(Name varName) {
        this.localVariableValues.remove(varName);
        this.localVariableCounts.remove(varName);
        this.rddVariableValues.remove(varName);
        this.dataFrameVariableValues.remove(varName);
    }

    /** Starts a scope with absent focus while retaining access to ordinary outer variables. */
    public void clearFocus() {
        FOCUS_VARIABLES.forEach(this::removeVariable);
        this.focusBoundary = true;
    }

    private boolean canInherit(Name name) {
        return this.parent != null && !(this.focusBoundary && FOCUS_VARIABLES.contains(name));
    }

    public void removeAllVariables() {
        this.localVariableValues.clear();
        this.localVariableCounts.clear();
        this.rddVariableValues.clear();
        this.dataFrameVariableValues.clear();
    }

    @Serial
    private void readObject(ObjectInputStream ois) throws IOException, ClassNotFoundException {
        ois.defaultReadObject();
        this.nestedQuery = true;
    }

    public Item getPosition() {
        if (this.localVariableValues.containsKey(Name.CONTEXT_POSITION)) {
            return this.localVariableValues.get(Name.CONTEXT_POSITION).get(0);
        }
        if (canInherit(Name.CONTEXT_POSITION)) {
            return this.parent.getPosition();
        }
        return null;
    }

    public void setPosition(long position) {
        List<Item> list = Arrays.asList(ItemFactory.getInstance().createLongItem(position));
        this.localVariableValues.put(Name.CONTEXT_POSITION, list);
    }

    public Item getLast() {
        if (this.localVariableValues.containsKey(Name.CONTEXT_COUNT)) {
            return this.localVariableValues.get(Name.CONTEXT_COUNT).get(0);
        }
        if (canInherit(Name.CONTEXT_COUNT)) {
            return this.parent.getLast();
        }
        return null;
    }

    public void setLast(long last) {
        List<Item> list = Arrays.asList(ItemFactory.getInstance().createLongItem(last));
        this.localVariableValues.put(Name.CONTEXT_COUNT, list);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("  Local:\n");
        for (Name name : this.localVariableValues.keySet()) {
            sb.append("    " + name + " (" + this.localVariableValues.get(name).size() + " items)\n");
            if (this.localVariableValues.get(name).size() == 1) {
                sb.append("      " + this.localVariableValues.get(name).get(0).serialize() + "\n");
                sb.append("      Mutability level: "
                        + this.localVariableValues.get(name).get(0).getMutabilityLevel()
                        + "\n");
            }
        }
        sb.append("  Counts:\n");
        for (Name name : this.localVariableCounts.keySet()) {
            sb.append("    " + name + " (" + this.localVariableCounts.get(name) + " items)\n");
        }
        sb.append("  RDD:\n");
        for (Name name : this.rddVariableValues.keySet()) {
            sb.append("    " + name + " (RDD)\n");
        }
        sb.append("  Data Frames:\n");
        for (Name name : this.dataFrameVariableValues.keySet()) {
            sb.append("    " + name + " (DF)\n");
        }
        if (this.parent != null) {
            sb.append("Parent variable values:\n");
            sb.append(this.parent.toString());
        }
        return sb.toString();
    }

    public void importModuleValues(VariableValues moduleValues) {
        for (Name name : moduleValues.localVariableValues.keySet()) {
            List<Item> items = moduleValues.localVariableValues.get(name);
            this.localVariableValues.put(name, items);
        }
        for (Name name : moduleValues.localVariableCounts.keySet()) {
            Item item = moduleValues.localVariableCounts.get(name);
            this.localVariableCounts.put(name, item);
        }
        for (Name name : moduleValues.rddVariableValues.keySet()) {
            JavaRDD<Item> items = moduleValues.rddVariableValues.get(name);
            this.rddVariableValues.put(name, items);
        }
        for (Name name : moduleValues.dataFrameVariableValues.keySet()) {
            HomogeneousItemDataFrame items = moduleValues.dataFrameVariableValues.get(name);
            this.dataFrameVariableValues.put(name, items);
        }
    }

    private VariableValues findNodeWithVariableDeclaration(Name varName) {
        VariableValues nodeWithVariableDecl = this;
        // Invariant: there is a node among the current node or its parents that contains the variable
        while (nodeWithVariableDecl != null && !containsLocally(nodeWithVariableDecl, varName)) {
            nodeWithVariableDecl = nodeWithVariableDecl.parent;
        }
        if (nodeWithVariableDecl == null) {
            throw new OurBadException("Changing undeclared variable value is not supported.");
        }
        return nodeWithVariableDecl;
    }

    public boolean containsLocally(VariableValues variableValues, Name varName) {
        return variableValues.localVariableValues.containsKey(varName)
                || variableValues.rddVariableValues.containsKey(varName)
                || variableValues.dataFrameVariableValues.containsKey(varName);
    }

    public void changeVariableValue(Name varName, List<Item> value) {
        VariableValues nodeWithVariableDecl = findNodeWithVariableDeclaration(varName);
        nodeWithVariableDecl.localVariableValues.put(varName, value);
    }

    public void changeVariableValue(Name varName, JavaRDD<Item> value) {
        VariableValues nodeWithVariableDecl = findNodeWithVariableDeclaration(varName);
        nodeWithVariableDecl.rddVariableValues.put(varName, value);
    }

    public void changeVariableValue(Name varName, HomogeneousItemDataFrame value) {
        VariableValues nodeWithVariableDecl = findNodeWithVariableDeclaration(varName);
        nodeWithVariableDecl.dataFrameVariableValues.put(varName, value);
    }
}
