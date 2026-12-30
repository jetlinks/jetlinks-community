/*
 * Copyright 2025 JetLinks https://www.jetlinks.cn
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jetlinks.community.iotdb.things;

import org.hswebframework.ezorm.core.param.Sort;
import org.hswebframework.ezorm.core.param.Term;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.jetlinks.community.Interval;
import org.jetlinks.community.iotdb.IoTDBRowSequencer;
import org.jetlinks.community.iotdb.utils.IoTDBSqlUtils;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IoTDBTreeQueryTest {

    private static final String PATH = "root.jetlinks.`properties_demo`";

    private static final IoTDBTreeThingDataHelper.TreeMetric ROWS =
        new IoTDBTreeThingDataHelper.TreeMetric("properties_demo", "deviceId", true, false, Map.of());
    private static final IoTDBTreeThingDataHelper.TreeMetric COLUMNS =
        new IoTDBTreeThingDataHelper.TreeMetric("properties_demo", "deviceId", false, false, Map.of());
    private static final IoTDBTreeThingDataHelper.TreeMetric LOGS =
        new IoTDBTreeThingDataHelper.TreeMetric("properties_demo", "deviceId", false, true, Map.of());

    @Test
    void shouldTurnThingAndPropertyTermsIntoPaths() {
        List<Term> terms = QueryParamEntity.newQuery()
            .where("deviceId", "dev-1")
            .in(ThingsDataConstants.COLUMN_PROPERTY_ID, List.of("temperature", "humidity"))
            .where(ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE, "gt", 10)
            .getParam()
            .getTerms();

        IoTDBTreeThingDataHelper.TreeQuery query = IoTDBTreeThingDataHelper.TreeQuery.of(PATH, ROWS, terms);

        assertEquals(PATH + ".`dev-1`.`temperature`, " + PATH + ".`dev-1`.`humidity`", query.from());
        assertEquals(" WHERE (`numberValue` > 10)", query.where());
        assertTrue(query.hasValueFilter());
    }

    @Test
    void shouldUseWildcardsWithoutPathTermsAndSequenceLevelForLogs() {
        assertEquals(PATH + ".*.*", IoTDBTreeThingDataHelper.TreeQuery.of(PATH, ROWS, List.of()).from());
        assertEquals(PATH + ".*", IoTDBTreeThingDataHelper.TreeQuery.of(PATH, COLUMNS, null).from());
        assertEquals(PATH + ".`a`.*", IoTDBTreeThingDataHelper.TreeQuery
            .of(PATH, LOGS, QueryParamEntity.newQuery().where("deviceId", "a").getParam().getTerms())
            .from());
    }

    @Test
    void shouldIntersectRepeatedPathTermsAndDetectEmptyResults() {
        List<Term> terms = QueryParamEntity.newQuery()
            .in("deviceId", List.of("a", "b"))
            .where("deviceId", "c")
            .getParam()
            .getTerms();

        assertTrue(IoTDBTreeThingDataHelper.TreeQuery.of(PATH, COLUMNS, terms).isEmpty());
    }

    @Test
    void shouldExtractPathTermsFromNestedAndGroups() {
        QueryParamEntity param = QueryParamEntity.newQuery()
            .where("temperature", "gte", 1)
            .getParam()
            .toNestQuery(query -> query.and("deviceId", "eq", "dev-1"))
            .getParam();

        IoTDBTreeThingDataHelper.TreeQuery query = IoTDBTreeThingDataHelper.TreeQuery.of(PATH, COLUMNS, param.getTerms());

        assertEquals(PATH + ".`dev-1`", query.from());
        assertEquals(" WHERE ((`temperature` >= 1))", query.where());
    }

    @Test
    void shouldRejectPathTermsThatCannotBecomePaths() {
        List<Term> or = QueryParamEntity.newQuery()
            .where("deviceId", "a")
            .or("deviceId", "eq", "b")
            .getParam()
            .getTerms();
        List<Term> like = QueryParamEntity.newQuery().where("deviceId", "like", "a%").getParam().getTerms();

        assertThrows(UnsupportedOperationException.class, () -> IoTDBTreeThingDataHelper.TreeQuery.of(PATH, COLUMNS, or));
        assertThrows(UnsupportedOperationException.class, () -> IoTDBTreeThingDataHelper.TreeQuery.of(PATH, COLUMNS, like));
    }

    @Test
    void shouldOrderByTimeDeviceAndMeasurements() {
        assertEquals(" ORDER BY TIME DESC", IoTDBTreeThingDataHelper.orderBy(ROWS, null));
        assertEquals(" ORDER BY TIME ASC, DEVICE DESC, `numberValue` DESC",
                     IoTDBTreeThingDataHelper.orderBy(ROWS, List.of(
                         new Sort("timestamp").asc(),
                         new Sort("deviceId").desc(),
                         new Sort("numberValue").desc())));
    }

    @Test
    void shouldQuoteAndParseTreePaths() {
        String node = IoTDBSqlUtils.quoteTreeNode("a.b`c");
        assertEquals("`a.b``c`", node);
        assertEquals(List.of("root", "jetlinks", "m-1", "a.b`c", "1001"),
                     IoTDBSqlUtils.parseTreePath("root.jetlinks.`m-1`." + node + ".`1001`"));
        assertEquals("a.b`c", IoTDBSqlUtils.unquoteTreeNode(node));
        assertEquals("plain", IoTDBSqlUtils.unquoteTreeNode("plain"));
        assertThrows(IllegalArgumentException.class, () -> IoTDBSqlUtils.parseTreePath("root.`open"));
    }

    @Test
    void shouldRenderTreeWhereWithEpochMillisForTime() {
        List<Term> terms = QueryParamEntity.newQuery()
            .where("timestamp", "gte", "2026-12-16 08:00:00")
            .where("status", "in", List.of("ok", "warn"))
            .getParam()
            .getTerms();

        String where = IoTDBSqlUtils.buildTreeWhere(terms);

        assertTrue(where.startsWith("WHERE (time >= "), where);
        assertTrue(where.matches("WHERE \\(time >= \\d+ AND `status` IN \\('ok', 'warn'\\)\\)"), where);
    }

    @Test
    void shouldAlignTableTimeBucketsToTheGivenOrigin() {
        assertEquals("1h", IoTDBSqlUtils.duration(Interval.ofHours(1)));
        assertEquals("3mo", IoTDBSqlUtils.duration(Interval.of("1q")));
        assertEquals("date_bin(1d, \"time\", 1765814400000)",
                     IoTDBSqlUtils.timeBucket(Interval.ofDays(1), 1_765_814_400_000L));
    }

    @Test
    void shouldNumberRowsOfTheSameMillisecond() {
        IoTDBRowSequencer sequencer = new IoTDBRowSequencer(2);
        assertEquals("0", sequencer.next(1));
        assertEquals("1", sequencer.next(1));
        assertEquals("0", sequencer.next(2));
        assertEquals("2", sequencer.next(1));
        // Only the most recent timestamps are tracked.
        sequencer.next(3);
        assertEquals("0", sequencer.next(1));
    }
}
