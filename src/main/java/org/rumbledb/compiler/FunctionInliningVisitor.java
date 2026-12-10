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
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.rumbledb.context.BuiltinFunctionCatalogue;
import org.rumbledb.context.Name;
import org.rumbledb.context.StaticContext;
import org.rumbledb.expressions.Expression;
import org.rumbledb.expressions.Node;
import org.rumbledb.expressions.arithmetic.AdditiveExpression;
import org.rumbledb.expressions.arithmetic.MultiplicativeExpression;
import org.rumbledb.expressions.arithmetic.UnaryExpression;
import org.rumbledb.expressions.flowr.Clause;
import org.rumbledb.expressions.flowr.FlworExpression;
import org.rumbledb.expressions.flowr.LetClause;
import org.rumbledb.expressions.flowr.ReturnClause;
import org.rumbledb.expressions.flowr.SimpleMapExpression;
import org.rumbledb.expressions.module.FunctionDeclaration;
import org.rumbledb.expressions.module.LibraryModule;
import org.rumbledb.expressions.module.MainModule;
import org.rumbledb.expressions.module.Prolog;
import org.rumbledb.expressions.postfix.FilterExpression;
import org.rumbledb.expressions.postfix.ObjectLookupExpression;
import org.rumbledb.expressions.primary.BooleanLiteralExpression;
import org.rumbledb.expressions.primary.DecimalLiteralExpression;
import org.rumbledb.expressions.primary.DoubleLiteralExpression;
import org.rumbledb.expressions.primary.FunctionCallExpression;
import org.rumbledb.expressions.primary.InlineFunctionExpression;
import org.rumbledb.expressions.primary.IntegerLiteralExpression;
import org.rumbledb.expressions.primary.NullLiteralExpression;
import org.rumbledb.expressions.primary.StringLiteralExpression;
import org.rumbledb.expressions.primary.VariableReferenceExpression;
import org.rumbledb.expressions.scripting.Program;
import org.rumbledb.expressions.typing.FunctionArgumentConversionExpression;
import org.rumbledb.expressions.update.AppendExpression;
import org.rumbledb.expressions.update.CreateCollectionExpression;
import org.rumbledb.expressions.update.DeleteExpression;
import org.rumbledb.expressions.update.DeleteIndexFromCollectionExpression;
import org.rumbledb.expressions.update.DeleteSearchFromCollectionExpression;
import org.rumbledb.expressions.update.EditCollectionExpression;
import org.rumbledb.expressions.update.InsertExpression;
import org.rumbledb.expressions.update.InsertIndexIntoCollectionExpression;
import org.rumbledb.expressions.update.InsertSearchIntoCollectionExpression;
import org.rumbledb.expressions.update.RenameExpression;
import org.rumbledb.expressions.update.ReplaceExpression;
import org.rumbledb.expressions.update.TransformExpression;
import org.rumbledb.expressions.update.TruncateCollectionExpression;
import org.rumbledb.expressions.xml.SlashExpr;
import org.rumbledb.types.BuiltinTypesCatalogue;
import org.rumbledb.types.SequenceType;

import static org.rumbledb.expressions.module.Prolog.getFunctionDeclarationFromProlog;

public class FunctionInliningVisitor extends CloneVisitor {

    private static final Set<String> CONTEXT_INDEPENDENT_MATH = Set.of(
            "pi", "exp", "exp10", "log", "log10", "pow", "sqrt", "sin", "cos", "tan", "asin", "acos", "atan", "atan2");

    private static final Set<String> CONTEXT_INDEPENDENT_HYPERBOLIC = Set.of("cosh", "sinh", "tanh");

    private Prolog prolog;
    private StaticContext mainContext;
    private boolean mayHaveFocus;

    private boolean canInlineImportedFunction(FunctionDeclaration declaration, InlineFunctionExpression function) {
        // Only directly imported declarations are candidates. Transitive lookup can see declarations that the
        // caller's static context does not expose.
        for (LibraryModule library : this.prolog.getImportedModules()) {
            Prolog libraryProlog = library.getProlog();
            if (libraryProlog.getFunctionDeclarations().contains(declaration)) {
                StaticContext libraryContext =
                        libraryProlog.getDeclarationContext(declaration, library.getStaticContext());
                return isContextIndependent(function, libraryContext);
            }
        }
        return false;
    }

    private boolean isContextIndependent(InlineFunctionExpression function, StaticContext libraryContext) {
        // An inlined body is rebuilt in the caller's static context. Admit only forms with known semantics there.
        return this.mainContext.getQueryLanguage() == libraryContext.getQueryLanguage()
                && !function.isExternal()
                && (function.getAnnotations() == null
                        || function.getAnnotations().isEmpty())
                && function.getParams().values().stream().allMatch(FunctionInliningVisitor::isContextIndependentType)
                && isContextIndependentType(function.getReturnType())
                && function.getBody().getStatements().isEmpty()
                && isContextIndependent(
                        function.getBody().getExpression(), function.getParams().keySet(), libraryContext);
    }

    private static boolean isContextIndependentType(SequenceType type) {
        var itemType = type.getItemType();
        return itemType == BuiltinTypesCatalogue.item
                || itemType == BuiltinTypesCatalogue.objectItem
                || itemType == BuiltinTypesCatalogue.arrayItem
                || itemType == BuiltinTypesCatalogue.stringItem
                || itemType == BuiltinTypesCatalogue.booleanItem
                || BuiltinTypesCatalogue.getBuiltinItemTypes().stream()
                        .anyMatch(builtin -> builtin == itemType && builtin.isNumeric());
    }

    private boolean isContextIndependent(Node node, Set<Name> parameters, StaticContext libraryContext) {
        if (node instanceof VariableReferenceExpression reference) {
            return parameters.contains(reference.getVariableName());
        }
        if (node instanceof FunctionCallExpression call) {
            if (call.isPartialApplication()
                    || getFunctionDeclarationFromProlog(this.prolog, call.getFunctionIdentifier()) != null) {
                return false;
            }
            var builtin = BuiltinFunctionCatalogue.getBuiltinFunction(call.getFunctionIdentifier(), libraryContext);
            if (builtin == null) {
                return false;
            }
            Name name = builtin.getIdentifier().getName();
            boolean knownMath =
                    Name.MATH_NS.equals(name.getNamespace()) && CONTEXT_INDEPENDENT_MATH.contains(name.getLocalName());
            boolean hyperbolic = Name.JN_NS.equals(name.getNamespace())
                    && CONTEXT_INDEPENDENT_HYPERBOLIC.contains(name.getLocalName());
            if (!knownMath && !hyperbolic) {
                return false;
            }
        } else if (!(node instanceof AdditiveExpression
                || node instanceof MultiplicativeExpression
                || node instanceof UnaryExpression
                || node instanceof ObjectLookupExpression
                || node instanceof IntegerLiteralExpression
                || node instanceof DecimalLiteralExpression
                || node instanceof DoubleLiteralExpression
                || node instanceof StringLiteralExpression
                || node instanceof BooleanLiteralExpression
                || node instanceof NullLiteralExpression)) {
            return false;
        }
        return node.getChildren().stream().allMatch(child -> isContextIndependent(child, parameters, libraryContext));
    }

    private boolean isVariableReferenced(Node expression, Name name) {
        if (expression instanceof VariableReferenceExpression variableReference) {
            return variableReference.getVariableName().equals(name);
        }
        if (expression instanceof Clause clause) {
            if (clause.getPreviousClause() != null && isVariableReferenced(clause.getPreviousClause(), name)) {
                return true;
            }
        }
        for (Node child : expression.getChildren()) {
            if (isVariableReferenced(child, name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether an expression may be updating: an update, or a call to a function declared updating. A copy-modify
     * expression only updates its copies, and a function item is not updating itself.
     */
    private boolean mayBeUpdating(Node node) {
        if (node instanceof InsertExpression
                || node instanceof DeleteExpression
                || node instanceof ReplaceExpression
                || node instanceof RenameExpression
                || node instanceof AppendExpression
                || node instanceof CreateCollectionExpression
                || node instanceof DeleteIndexFromCollectionExpression
                || node instanceof DeleteSearchFromCollectionExpression
                || node instanceof EditCollectionExpression
                || node instanceof InsertIndexIntoCollectionExpression
                || node instanceof InsertSearchIntoCollectionExpression
                || node instanceof TruncateCollectionExpression) {
            return true;
        }
        if (node instanceof TransformExpression transform) {
            return mayBeUpdating(transform.getReturnExpression());
        }
        if (node instanceof InlineFunctionExpression) {
            return false;
        }
        if (node instanceof FunctionCallExpression call) {
            FunctionDeclaration target = getFunctionDeclarationFromProlog(this.prolog, call.getFunctionIdentifier());
            if (target != null && ((InlineFunctionExpression) target.getExpression()).isUpdating()) {
                return true;
            }
        }
        if (node instanceof Clause clause && clause.getPreviousClause() != null) {
            if (mayBeUpdating(clause.getPreviousClause())) {
                return true;
            }
        }
        for (Node child : node.getChildren()) {
            if (child != null && mayBeUpdating(child)) {
                return true;
            }
        }
        return false;
    }

    private boolean isVariableReferencedAfter(List<Expression> expressions, Name name, int index) {
        for (int i = index + 1; i < expressions.size(); i++) {
            if (isVariableReferenced(expressions.get(i), name)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Node visitMainModule(MainModule mainModule, Node argument) {
        this.prolog = mainModule.getProlog();
        this.mainContext = mainModule.getStaticContext();
        this.mayHaveFocus = this.prolog.hasContextItemDeclaration();
        MainModule result = new MainModule(
                mainModule.getProlog(),
                (Program) visit(mainModule.getProgram(), mainModule.getProlog()),
                mainModule.getMetadata());
        result.setStaticContext(mainModule.getStaticContext());
        return result;
    }

    @Override
    public Node visitSlashExpr(SlashExpr expression, Node argument) {
        boolean previousFocus = this.mayHaveFocus;
        this.mayHaveFocus = true;
        Node result = super.visitSlashExpr(expression, argument);
        this.mayHaveFocus = previousFocus;
        return result;
    }

    @Override
    public Node visitSimpleMapExpr(SimpleMapExpression expression, Node argument) {
        boolean previousFocus = this.mayHaveFocus;
        this.mayHaveFocus = true;
        Node result = super.visitSimpleMapExpr(expression, argument);
        this.mayHaveFocus = previousFocus;
        return result;
    }

    @Override
    public Node visitFilterExpression(FilterExpression expression, Node argument) {
        boolean previousFocus = this.mayHaveFocus;
        this.mayHaveFocus = true;
        Node result = super.visitFilterExpression(expression, argument);
        this.mayHaveFocus = previousFocus;
        return result;
    }

    // An inlined call converts its arguments exactly like the function call it replaces.
    private static Expression convertArgument(
            Expression argument, SequenceType parameterType, FunctionCallExpression call) {
        return new FunctionArgumentConversionExpression(
                argument, parameterType, call.getFunctionIdentifier().getName(), argument.getMetadata());
    }

    // Return value errors are reported at the function body, as when the function is called without inlining.
    private static FunctionArgumentConversionExpression convertReturnValue(
            Expression value, SequenceType returnType, FunctionCallExpression call, InlineFunctionExpression function) {
        return new FunctionArgumentConversionExpression(
                value,
                returnType,
                call.getFunctionIdentifier().getName(),
                true,
                function.getBody().getMetadata());
    }

    // Inlining is disabled for functions that:
    // 1. Are sequential.
    // 2. Contain an exit statement.
    // It is also disabled at call sites with a focus that an inlined body could see, and for calls with an
    // argument that may be updating,
    // which is an error (XUST0001). Updating expressions are classified after inlining, which binds an unused
    // argument in a let clause that is then removed, so the call is kept for this error to be reported.
    @Override
    public Node visitFunctionCall(FunctionCallExpression expression, Node argument) {
        FunctionDeclaration targetFunction =
                getFunctionDeclarationFromProlog(this.prolog, expression.getFunctionIdentifier());
        InlineFunctionExpression inlineFunction =
                targetFunction == null ? null : (InlineFunctionExpression) targetFunction.getExpression();
        boolean imported =
                targetFunction != null && !this.prolog.getFunctionDeclarations().contains(targetFunction);
        if (this.mayHaveFocus
                || expression.isPartialApplication()
                || inlineFunction == null
                || targetFunction.isRecursive()
                || inlineFunction.isSequential()
                || inlineFunction.hasExitStatement()
                || (imported && !canInlineImportedFunction(targetFunction, inlineFunction))
                || expression.getArguments().stream().anyMatch(arg -> arg != null && mayBeUpdating(arg))) {
            List<Expression> arguments = new ArrayList<>();
            for (Expression arg : expression.getArguments()) {
                arguments.add(arg == null ? null : (Expression) visit(arg, argument));
            }
            FunctionCallExpression result =
                    new FunctionCallExpression(expression.getFunctionName(), arguments, expression.getMetadata());
            result.setStaticSequenceType(expression.getStaticSequenceType());
            return result;
        }
        // The approved imported subset has no statements. Expose the expression directly to native SQL planning.
        Expression body = (Expression)
                visit(imported ? inlineFunction.getBody().getExpression() : inlineFunction.getBody(), argument);
        List<Name> paramNames = new ArrayList<>(inlineFunction.getParams().keySet());
        if (expression.getArguments().isEmpty()) {
            if (inlineFunction.getReturnType() != null) {
                FunctionArgumentConversionExpression result =
                        convertReturnValue(body, inlineFunction.getReturnType(), expression, inlineFunction);
                result.setSequential(inlineFunction.isSequential());
                return result;
            }
            return body;
        }
        body.setStaticSequenceType(inlineFunction.getReturnType());
        // The return value is converted inside the FLWOR expression, which binds the arguments and is evaluated once,
        // so that conversion errors are reported at the body, not at the call.
        Expression returnValue = inlineFunction.getReturnType() == null
                ? body
                : convertReturnValue(body, inlineFunction.getReturnType(), expression, inlineFunction);
        ReturnClause returnClause = new ReturnClause(returnValue, expression.getMetadata());
        // The arguments are bound and converted in order, like the arguments of a call. A parameter that a later
        // argument reads would hide the variable it reads, so its argument is bound to a temporary variable, which is
        // assigned to the parameter once every argument is bound.
        List<Clause> clauses = new ArrayList<>();
        List<Clause> assignmentClauses = new ArrayList<>();
        for (int i = 0; i < expression.getArguments().size(); i++) {
            Name paramName = paramNames.get(i);
            Expression argumentExpression =
                    (Expression) visit(expression.getArguments().get(i), argument);
            // Every argument is converted, even a variable with the name of the parameter.
            Expression convertedArgument = convertArgument(
                    argumentExpression, inlineFunction.getParams().get(paramName), expression);
            if (isVariableReferencedAfter(expression.getArguments(), paramName, i)) {
                Name temporaryName = Name.createVariableInNoNamespace(
                        String.format("param%s", UUID.randomUUID().toString().replaceAll("-", "")));
                clauses.add(new LetClause(temporaryName, null, convertedArgument, expression.getMetadata()));
                assignmentClauses.add(new LetClause(
                        paramName,
                        null,
                        new VariableReferenceExpression(temporaryName, expression.getMetadata()),
                        expression.getMetadata()));
            } else {
                clauses.add(new LetClause(paramName, null, convertedArgument, expression.getMetadata()));
            }
        }
        clauses.addAll(assignmentClauses);
        clauses.add(returnClause);
        for (int i = 0; i + 1 < clauses.size(); i++) {
            clauses.get(i).chainWith(clauses.get(i + 1));
        }
        return new FlworExpression(returnClause, expression.getMetadata());
    }
}
