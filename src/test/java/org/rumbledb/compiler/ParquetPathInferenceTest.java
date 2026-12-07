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
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.rumbledb.bindings.ExternalBindings;
import org.rumbledb.bindings.FileBinding;
import org.rumbledb.bindings.LexicalBinding;
import org.rumbledb.config.CompilationConfiguration;
import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.context.Name;
import org.rumbledb.expressions.ExecutionMode;
import org.rumbledb.expressions.Expression;

class ParquetPathInferenceTest {

    private static final URI QUERY_URI =
            Path.of("src/test/resources/queries/plan.jq").toAbsolutePath().toUri();
    private static final Name PATH = Name.createVariableInNoNamespace("path");
    private static final String PROJECTION = "for $row in parquet-file($path) return $row.int64";

    @Test
    void aRelativeAnyUriDefaultUsesTheQueryBase() {
        Expression result = compile(
                "declare variable $path as anyURI external := anyURI(\"sample-json.snappy.parquet\"); " + PROJECTION,
                ExternalBindings.empty());
        assertDataFrameProjection(result);
    }

    @Test
    void aCommandLineBindingSupersedesTheDefaultAndUsesTheWorkingDirectoryForAnyUri() {
        ExternalBindings bindings = ExternalBindings.empty();
        bindings.bind(PATH, new LexicalBinding("src/test/resources/queries/sample-json.snappy.parquet"));
        Expression result = compile(
                "declare variable $path as anyURI external := anyURI(\"multirow.parquet\"); " + PROJECTION, bindings);
        assertDataFrameProjection(result);
    }

    @Test
    void aStringBindingUsesTheQueryBase() {
        ExternalBindings bindings = ExternalBindings.empty();
        bindings.bind(PATH, new LexicalBinding("sample-json.snappy.parquet"));
        assertDataFrameProjection(compile("declare variable $path as string external; " + PROJECTION, bindings));
    }

    @Test
    void aShadowingLocalVariableDoesNotUseTheGlobalSchema() {
        Expression result = compile(
                """
                    declare variable $path as string external := "sample-json.snappy.parquet";
                    let $path := "multirow.parquet"
                    """
                        + PROJECTION,
                ExternalBindings.empty());
        assertEquals(ExecutionMode.RDD, result.getHighestExecutionMode(VisitorConfig.RUNTIME_PLAN_GENERATION));
    }

    @Test
    void aBindingThatCannotBeResolvedStaticallyDoesNotUseTheDefaultSchema() {
        ExternalBindings bindings = ExternalBindings.empty();
        bindings.bind(PATH, new FileBinding("unread-path.txt"));
        Expression result = compile(
                "declare variable $path as string external := \"sample-json.snappy.parquet\"; " + PROJECTION, bindings);
        assertEquals(ExecutionMode.RDD, result.getHighestExecutionMode(VisitorConfig.RUNTIME_PLAN_GENERATION));
    }

    private static Expression compile(String query, ExternalBindings bindings) {
        return CompilationPipeline.compileMainModule(
                        query,
                        QUERY_URI,
                        new CompilationConfiguration(RumbleConfiguration.defaultConfiguration()),
                        bindings)
                .getExpression();
    }

    private static void assertDataFrameProjection(Expression result) {
        assertEquals(ExecutionMode.DATAFRAME, result.getHighestExecutionMode(VisitorConfig.RUNTIME_PLAN_GENERATION));
        assertEquals("xs:integer*", result.getStaticSequenceType().toString());
    }
}
