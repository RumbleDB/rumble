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
package org.rumbledb.runtime.misc;

import java.io.Serializable;
import java.time.ZoneOffset;
import java.util.Objects;

import lombok.Getter;

import org.rumbledb.api.Item;
import org.rumbledb.context.Name;
import org.rumbledb.exceptions.ExceptionMetadata;

/**
 * Serializable adapter for using atomic value comparison in distributed hash operations.
 */
public final class AtomicValueComparisonKey implements Serializable {

    private static final long serialVersionUID = 1L;

    @Getter
    private final Item item;

    private final Item comparisonItem;
    private final ZoneOffset implicitTimezone;

    public AtomicValueComparisonKey(
            Item item, String collationUri, ExceptionMetadata exceptionMetadata, ZoneOffset implicitTimezone) {
        this.item = item;
        this.comparisonItem = CollationSupport.normalizeItemForCollation(item, collationUri, exceptionMetadata);
        this.implicitTimezone = implicitTimezone;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof AtomicValueComparisonKey otherKey
                && Objects.equals(this.implicitTimezone, otherKey.implicitTimezone)
                && AtomicValueComparison.equal(
                        this.comparisonItem,
                        otherKey.comparisonItem,
                        Name.DEFAULT_COLLATION_NS,
                        ExceptionMetadata.EMPTY_METADATA,
                        this.implicitTimezone);
    }

    @Override
    public int hashCode() {
        return AtomicValueComparison.hash(this.comparisonItem);
    }
}
