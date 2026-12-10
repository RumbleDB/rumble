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

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.rumbledb.api.Item;
import org.rumbledb.api.Rumble;
import org.rumbledb.bindings.ExternalBindings;
import org.rumbledb.config.CompilationConfiguration;
import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.context.Name;
import org.rumbledb.errorcodes.ErrorCode;
import org.rumbledb.exceptions.RumbleException;
import org.rumbledb.expressions.AbstractNodeVisitor;
import org.rumbledb.expressions.Node;
import org.rumbledb.expressions.module.MainModule;
import org.rumbledb.expressions.primary.FunctionCallExpression;

class FunctionInliningTest {
    private static final URI QUERY_URI = URI.create("file:///inlining.xq");
    private static final String FUNCTION = "declare function local:f($a as xs:integer) { $a }; ";

    @Test
    void inlinedCallsConvertArgumentsLikeTheCallTheyReplace() {
        String query = FUNCTION + "local:f(<a>1</a>) instance of xs:integer";
        assertFalse(containsCall(query), "A function with a typed parameter should be inlined");
        // The element is atomized and its untyped value cast to the parameter type.
        assertTrue(run(query).getBooleanValue());
    }

    @Test
    void inlinedCallsRejectArgumentsOfTheWrongType() {
        RumbleException exception = assertThrows(RumbleException.class, () -> run(FUNCTION + "local:f(\"x\")"));
        assertEquals(ErrorCode.UnexpectedTypeErrorCode, exception.getErrorCode());
    }

    private static Item run(String query) {
        return new Rumble(RumbleConfiguration.defaultConfiguration())
                .runQuery(query, QUERY_URI)
                .getAsList()
                .get(0);
    }

    @Test
    void inlinesImportedNumericExpressionWithObjectLookups(@TempDir Path directory) throws IOException {
        var queryUri = importedQuery(
                directory,
                """
                    declare function lib:f($a, $b) {
                        sqrt(2 * $a.pt * $b.pt * (cosh($a.eta - $b.eta) - cos($a.phi - $b.phi)))
                    };
                    """);
        String query = "import module namespace lib = 'urn:inline' at 'lib.jq'; "
                + "lib:f({'pt': 1, 'eta': 0, 'phi': 0}, {'pt': 1, 'eta': 0, 'phi': 0})";
        assertFalse(containsImportedCall(query, queryUri));
        assertEquals(
                0.0,
                new Rumble(RumbleConfiguration.defaultConfiguration())
                        .runQuery(query, queryUri)
                        .getAsList()
                        .get(0)
                        .getDoubleValue());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "declare function lib:f($a, $b) { default-collation() };",
                "declare function lib:f($a, $b) { format-number($a, '0.0') };",
                "declare function lib:f($a, $b) { position() };",
                "declare variable $lib:offset := 3; declare function lib:f($a, $b) { $a + $lib:offset };",
                "declare function lib:g($a) { $a }; declare function lib:f($a, $b) { lib:g($a) };"
            })
    void retainsImportedCallWhenItsContextIndependenceIsUnknown(String library, @TempDir Path directory)
            throws IOException {
        URI queryUri = importedQuery(directory, library);
        String query = "import module namespace lib = 'urn:inline' at 'lib.jq'; lib:f(1, 2)";
        assertTrue(containsImportedCall(query, queryUri));
    }

    private static URI importedQuery(Path directory, String library) throws IOException {
        Files.writeString(directory.resolve("lib.jq"), "module namespace lib = 'urn:inline';\n" + library);
        return directory.resolve("main.jq").toUri();
    }

    private static boolean containsImportedCall(String query, URI queryUri) {
        return containsCall(query, queryUri, new Name("urn:inline", "lib", "f"));
    }

    private static boolean containsCall(String query) {
        return containsCall(query, QUERY_URI, null);
    }

    private static boolean containsCall(String query, URI queryUri, Name target) {
        MainModule module = CompilationPipeline.compileMainModule(
                query,
                queryUri,
                new CompilationConfiguration(RumbleConfiguration.defaultConfiguration()),
                ExternalBindings.empty());
        return new AbstractNodeVisitor<Boolean>() {
            @Override
            protected Boolean defaultAction(Node node, Boolean found) {
                return found
                        || (node instanceof FunctionCallExpression call
                                && (target == null || target.equals(call.getFunctionName())))
                        || visitDescendants(node, false);
            }
        }.visit(module.getProgram(), false);
    }
}
