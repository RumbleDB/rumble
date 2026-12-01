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
package org.rumbledb.runtime.functions.sequences.value;

import java.io.Serial;
import java.time.ZoneOffset;
import java.util.List;

import org.apache.spark.api.java.JavaRDD;

import org.rumbledb.api.Item;
import org.rumbledb.context.DynamicContext;
import org.rumbledb.context.RuntimeStaticContext;
import org.rumbledb.exceptions.CannotAtomizeException;
import org.rumbledb.exceptions.ExceptionMetadata;
import org.rumbledb.items.ItemFactory;
import org.rumbledb.runtime.cursor.AbstractLocalCursor;
import org.rumbledb.runtime.cursor.Cursor;
import org.rumbledb.runtime.misc.AtomicValueComparison;
import org.rumbledb.runtime.misc.CollationSupport;
import org.rumbledb.runtime.misc.TimezoneSupport;
import org.rumbledb.runtime.plan.ItemRuntimePlan;
import org.rumbledb.runtime.plan.LocalRuntimePlan;
import org.rumbledb.runtime.plan.RDDRuntimePlan;

public class IndexOfFunctionIterator extends ItemRuntimePlan implements LocalRuntimePlan<Item>, RDDRuntimePlan<Item> {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ItemRuntimePlan sequenceIterator;
    private final ItemRuntimePlan searchIterator;

    public IndexOfFunctionIterator(List<ItemRuntimePlan> arguments, RuntimeStaticContext staticContext) {
        super(arguments, staticContext);
        this.sequenceIterator = this.getChild(0);
        this.searchIterator = this.getChild(1);
    }

    @Override
    public Cursor<Item> createNativeCursor(DynamicContext context) {
        return new IndexOfLocalCursor(context);
    }

    private String resolveCollation(DynamicContext context) {
        return CollationSupport.resolveCollationArgument(
                this.getChildren().size() > 2 ? this.getChild(2) : null,
                context,
                getRuntimeStaticContext(),
                getMetadata());
    }

    @Override
    public JavaRDD<Item> createNativeRDD(DynamicContext context) {
        String collation = resolveCollation(context);
        ZoneOffset implicitTimezone = TimezoneSupport.xqueryImplicitTimezone(context, getRuntimeStaticContext());
        Item search = this.searchIterator.materializeFirstOrNull(context);
        boolean searchIsNaN = isItemNaN(search);
        ExceptionMetadata metadata = getMetadata();

        JavaRDD<Item> childRDD = this.sequenceIterator.getRDD(context);
        return childRDD.zipWithIndex()
                .filter(item -> matches(item._1(), search, searchIsNaN, collation, metadata, implicitTimezone))
                .map(item -> ItemFactory.getInstance().createIntItem(item._2.intValue() + 1));
    }

    private static boolean matches(
            Item item,
            Item search,
            boolean searchIsNaN,
            String collation,
            ExceptionMetadata metadata,
            ZoneOffset implicitTimezone) {
        if (!item.isAtomic()) {
            throw new CannotAtomizeException(
                    "Invalid args. index-of can't be performed with a non-atomic in the input sequence", metadata);
        }
        if (search == null || searchIsNaN) {
            return false;
        }
        return AtomicValueComparison.equal(item, search, collation, metadata, implicitTimezone);
    }

    private static boolean isItemNaN(Item item) {
        return item != null && (item.isDouble() || item.isFloat()) && item.isNaN();
    }

    private final class IndexOfLocalCursor extends AbstractLocalCursor<Item> {

        private final DynamicContext context;
        private final ZoneOffset implicitTimezone;
        private Cursor<Item> sequenceCursor;
        private Item search;
        private boolean searchIsNaN;
        private String collation;
        private Item nextResult;
        private int index;

        private IndexOfLocalCursor(DynamicContext context) {
            super(IndexOfFunctionIterator.this.getMetadata());
            this.context = context;
            this.implicitTimezone = TimezoneSupport.xqueryImplicitTimezone(
                    context, IndexOfFunctionIterator.this.getRuntimeStaticContext());
        }

        @Override
        protected void openLocal() {
            this.collation = IndexOfFunctionIterator.this.resolveCollation(this.context);
            this.search = IndexOfFunctionIterator.this.searchIterator.materializeFirstOrNull(this.context);
            this.searchIsNaN = isItemNaN(this.search);
            this.sequenceCursor = IndexOfFunctionIterator.this.sequenceIterator.getCursor(this.context);
            this.index = 0;
            advance();
        }

        private void advance() {
            this.nextResult = null;
            while (this.sequenceCursor.hasNext()) {
                Item item = this.sequenceCursor.next();
                this.index++;
                if (matches(
                        item, this.search, this.searchIsNaN, this.collation, getMetadata(), this.implicitTimezone)) {
                    this.nextResult = ItemFactory.getInstance().createIntItem(this.index);
                    return;
                }
            }
        }

        @Override
        protected boolean hasNextLocal() {
            return this.nextResult != null;
        }

        @Override
        protected Item nextLocal() {
            if (this.nextResult == null) {
                throw invalidState("No more index-of results are available.");
            }
            Item result = this.nextResult;
            advance();
            return result;
        }

        @Override
        protected void closeLocal() {
            if (this.sequenceCursor != null) {
                this.sequenceCursor.close();
                this.sequenceCursor = null;
            }
            this.search = null;
            this.searchIsNaN = false;
            this.nextResult = null;
            this.collation = null;
            this.index = 0;
        }
    }
}
