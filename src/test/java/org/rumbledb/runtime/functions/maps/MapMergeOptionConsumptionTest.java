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
package org.rumbledb.runtime.functions.maps;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.rumbledb.api.Item;
import org.rumbledb.config.RumbleConfiguration;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.errorcodes.ErrorCode;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.exceptions.RumbleException;
import org.rumbledb.expressions.ExecutionMode;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.items.MapItem;
import org.rumbledb.runtime.ConstantRuntimeIterator;
import org.rumbledb.types.SequenceType;

class MapMergeOptionConsumptionTest {

    @Test
    void rejectsNonSingletonDuplicatesWithoutReadingTheWholeSequence() {
        RumbleConfiguration configuration = RumbleConfiguration.builder()
                .configureSemantics(semantics -> semantics.queryLanguage("xquery31"))
                .build();
        ExceptionMetadata metadata = ExceptionMetadata.EMPTY_METADATA;
        RuntimeStaticContext staticContext = RuntimeStaticContext.builder()
                .configuration(configuration)
                .staticType(SequenceType.createSequenceType("item*"))
                .executionMode(ExecutionMode.LOCAL)
                .metadata(metadata)
                .build();
        ItemFactory items = ItemFactory.getInstance();
        CountingOptionValues values = new CountingOptionValues(items.createStringItem("use-first"));
        Item options = new MapItem(List.of(items.createStringItem("duplicates")), List.of(values), metadata);
        Item input =
                new MapItem(List.of(items.createStringItem("k")), List.of(List.of(items.createIntItem(1))), metadata);
        MapMergeFunctionIterator merge = new MapMergeFunctionIterator(
                List.of(
                        new ConstantRuntimeIterator(input, staticContext),
                        new ConstantRuntimeIterator(options, staticContext)),
                staticContext);

        RumbleException error =
                assertThrows(RumbleException.class, () -> merge.evaluateAtMostOne(new DynamicContext(configuration)));
        assertEquals(ErrorCode.UnexpectedTypeErrorCode, error.getErrorCode());
        assertTrue(values.reads <= 2, () -> "Read " + values.reads + " option items to detect a non-singleton");
    }

    private static final class CountingOptionValues extends AbstractList<Item> {
        private final Item value;
        private int reads;

        private CountingOptionValues(Item value) {
            this.value = value;
        }

        @Override
        public Item get(int index) {
            Objects.checkIndex(index, size());
            this.reads++;
            return this.value;
        }

        @Override
        public int size() {
            return 10_000;
        }
    }
}
