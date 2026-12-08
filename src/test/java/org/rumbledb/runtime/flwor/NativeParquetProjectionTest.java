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
package org.rumbledb.runtime.flwor;

import java.nio.file.Path;
import java.util.List;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.rumbledb.api.Rumble;
import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.spark.SparkSessionManager;

class NativeParquetProjectionTest {

    @Test
    void nestedLookupStaysInTheDataFrameAndSkipsMissingFields(@TempDir Path directory) {
        String parquet = directory.resolve("events.parquet").toUri().toString();
        SparkSessionManager.getInstance()
                .getOrCreateSession()
                .sql(
                        """
                        SELECT named_struct('pt', CAST(42 AS FLOAT)) AS MET
                        UNION ALL SELECT CAST(NULL AS STRUCT<pt: FLOAT>)
                        UNION ALL SELECT named_struct('pt', CAST(NULL AS FLOAT))
                        """)
                .write()
                .parquet(parquet);
        String query =
                """
                    for $event in parquet-file("%s")
                    return $event.MET.pt
                    """
                        .formatted(parquet);

        Dataset<Row> result = new Rumble(RumbleConfiguration.defaultConfiguration())
                .runQuery(query)
                .getAsDataFrame();
        String plan = result.queryExecution().optimizedPlan().toString();
        assertFalse(plan.contains("LogicalRDD"), plan);
        assertEquals(
                List.of(42f),
                result.collectAsList().stream().map(row -> row.getFloat(0)).toList());
    }

    @Test
    void nativeArrayPredicateUsesTheElementSchema(@TempDir Path directory) {
        String parquet = directory.resolve("events.parquet").toUri().toString();
        SparkSessionManager.getInstance()
                .getOrCreateSession()
                .sql(
                        """
                        SELECT 1 AS id, array(named_struct('pt', 50), named_struct('pt', 60)) AS jets
                        UNION ALL SELECT 2, array(named_struct('pt', 50), named_struct('pt', 40))
                        UNION ALL SELECT 3, array(named_struct('pt', 50), named_struct('pt', CAST(NULL AS INT)))
                        UNION ALL SELECT 4, CAST(NULL AS ARRAY<STRUCT<pt: INT>>)
                        """)
                .write()
                .parquet(parquet);
        String query =
                """
                    for $event in parquet-file("%s")
                    where count($event.jets[][$$.pt gt 40]) gt 1
                    return $event.id
                    """
                        .formatted(parquet);

        Dataset<Row> result = new Rumble(RumbleConfiguration.defaultConfiguration())
                .runQuery(query)
                .getAsDataFrame();
        String plan = result.queryExecution().optimizedPlan().toString();
        assertTrue(plan.contains("lambdafunction"), plan);
        assertFalse(plan.contains("whereClauseUDF"), plan);
        assertEquals(
                List.of(1),
                result.collectAsList().stream().map(row -> row.getInt(0)).toList());
    }
}
