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

    StaticFilePaths(ExternalBindings externalBindings) {
        this.externalBindings = externalBindings;
    }

    void register(VariableDeclaration declaration, StaticContext context) {
        if (!declaration.isAssignable()) {
            this.declarations.put(context.getInScopeVariable(declaration.getVariableName()), declaration);
        }
    }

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

    private static Item uriLiteral(StringLiteralExpression literal) {
        return CastIterator.castItemToType(
                ItemFactory.getInstance().createStringItem(literal.getValue()),
                BuiltinTypesCatalogue.anyURIItem,
                literal.getMetadata());
    }
}
