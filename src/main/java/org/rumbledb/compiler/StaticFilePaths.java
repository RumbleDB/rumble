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

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

import org.rumbledb.api.Item;
import org.rumbledb.bindings.Binding;
import org.rumbledb.bindings.ExternalBindings;
import org.rumbledb.bindings.LexicalBinding;
import org.rumbledb.context.ConstructorFunctionResolver;
import org.rumbledb.context.InScopeVariable;
import org.rumbledb.context.StaticContext;
import org.rumbledb.expressions.Expression;
import org.rumbledb.expressions.module.VariableDeclaration;
import org.rumbledb.expressions.primary.FunctionCallExpression;
import org.rumbledb.expressions.primary.StringLiteralExpression;
import org.rumbledb.expressions.primary.VariableReferenceExpression;
import org.rumbledb.expressions.typing.CastExpression;
import org.rumbledb.expressions.typing.TreatExpression;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.functions.input.FileSystemUtil;
import org.rumbledb.runtime.typing.CastIterator;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

/** Resolves immutable global path inputs without evaluating queries during compilation. */
final class StaticFilePaths {

    private final ExternalBindings externalBindings;
    // Binding identity keeps a local variable that shadows a global from inheriting its path.
    private final Map<InScopeVariable, VariableDeclaration> declarations = new IdentityHashMap<>();

    /**
     * Creates a resolver for one compilation using the external bindings supplied for that query.
     *
     * @param externalBindings bindings available before the query starts
     */
    StaticFilePaths(ExternalBindings externalBindings) {
        this.externalBindings = externalBindings;
    }

    /**
     * Records an immutable global declaration under its lexical binding. Using the binding lets a later lookup
     * distinguish the global from a local variable with the same name. Assignable declarations are skipped because
     * their values can change during execution.
     *
     * @param declaration global variable that has been entered in the static context
     * @param context static context holding the declaration's binding
     */
    void register(VariableDeclaration declaration, StaticContext context) {
        if (!declaration.isAssignable()) {
            this.declarations.put(context.getInScopeVariable(declaration.getVariableName()), declaration);
        }
    }

    /**
     * Looks up the reference in its lexical scope and checks whether the bound global has a path known at compile
     * time. A supplied external binding takes precedence over the literal default, and the resolved value must match
     * the variable's declared sequence type.
     *
     * @param reference direct reference used as the file path
     * @return the path, or an empty result if the effective value is unknown or has an incompatible type
     */
    Optional<String> resolve(VariableReferenceExpression reference) {
        StaticContext context = reference.getStaticContext();
        if (!context.isInScope(reference.getVariableName())) {
            return Optional.empty();
        }
        VariableDeclaration declaration =
                this.declarations.get(context.getInScopeVariable(reference.getVariableName()));
        if (declaration == null) {
            return Optional.empty();
        }

        Binding binding = declaration.external()
                ? this.externalBindings.get(declaration.getVariableName()).orElse(null)
                : null;
        Item item = binding == null ? literalDefault(declaration.getExpression()) : boundValue(binding, declaration);
        if (item != null && new SequenceType(item.getDynamicType()).isSubtypeOf(declaration.getSequenceType())) {
            return Optional.of(item.getStringValue());
        }
        return Optional.empty();
    }

    /**
     * Converts a lexical external binding to a path item. For a variable declared as {@code xs:anyURI}, a relative
     * path is resolved against the working directory, as it is at runtime. A string path keeps its original spelling
     * so the file reader can resolve it against the query's base URI.
     *
     * @param binding value supplied for the external variable
     * @param declaration declaration that supplies the expected item type
     * @return the string or URI item, or {@code null} for other binding kinds
     */
    private static Item boundValue(Binding binding, VariableDeclaration declaration) {
        if (binding instanceof LexicalBinding lexical) {
            // CLI xs:anyURI bindings are relative to the working directory, unlike query literals.
            if (declaration.getSequenceType().getItemType().equals(BuiltinTypesCatalogue.anyURIItem)) {
                return ItemFactory.getInstance()
                        .createAnyURIItem(FileSystemUtil.resolveURIAgainstWorkingDirectory(
                                        lexical.getValue(), declaration.getMetadata())
                                .toString());
            }
            return ItemFactory.getInstance().createStringItem(lexical.getValue());
        }
        return null;
    }

    /**
     * Extracts a string literal or a string literal passed to an {@code xs:anyURI} cast or constructor. If a
     * {@code treat as} wraps the literal, the extracted value must satisfy that type check. Other expressions are
     * left for runtime evaluation.
     *
     * @param expression global initializer, which may be absent
     * @return the literal item, or {@code null} when the initializer cannot be resolved statically
     */
    private static Item literalDefault(Expression expression) {
        if (expression instanceof TreatExpression treat) {
            Item item = literalDefault(treat.getMainExpression());
            return item != null && new SequenceType(item.getDynamicType()).isSubtypeOf(treat.getSequenceType())
                    ? item
                    : null;
        }
        if (expression instanceof StringLiteralExpression literal) {
            return ItemFactory.getInstance().createStringItem(literal.getValue());
        }
        if (expression instanceof CastExpression cast
                && cast.getSequenceType().getItemType().equals(BuiltinTypesCatalogue.anyURIItem)
                && cast.getMainExpression() instanceof StringLiteralExpression literal) {
            return uriLiteral(literal);
        }
        if (expression instanceof FunctionCallExpression call
                && call.getArguments().size() == 1
                && "anyURI".equals(call.getFunctionName().getLocalName())
                && call.getArguments().get(0) instanceof StringLiteralExpression literal) {
            var constructor = ConstructorFunctionResolver.resolveBuiltIn(
                    call.getFunctionIdentifier(), call.getStaticContext().getQueryLanguage());
            if (constructor != null
                    && constructor.signature().getReturnType().getItemType().equals(BuiltinTypesCatalogue.anyURIItem)) {
                return uriLiteral(literal);
            }
        }
        return null;
    }

    /**
     * Applies the runtime {@code xs:anyURI} cast rules to a string literal. Relative URI values stay relative here
     * so the file reader can resolve them against the query's base URI.
     *
     * @param literal string argument to a URI cast or constructor
     * @return the URI item, or {@code null} if the cast fails
     */
    private static Item uriLiteral(StringLiteralExpression literal) {
        return CastIterator.castItemToType(
                ItemFactory.getInstance().createStringItem(literal.getValue()),
                BuiltinTypesCatalogue.anyURIItem,
                literal.getMetadata());
    }
}
