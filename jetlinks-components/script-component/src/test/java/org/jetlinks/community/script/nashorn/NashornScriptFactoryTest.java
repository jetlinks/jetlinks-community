/*
 * Copyright 2026 JetLinks https://www.jetlinks.cn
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
package org.jetlinks.community.script.nashorn;

import org.jetlinks.community.script.CompiledScript;
import org.jetlinks.community.script.JavaScriptFactoryTest;
import org.jetlinks.community.script.Script;
import org.jetlinks.community.script.jsr223.JavaScriptFactory;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class NashornScriptFactoryTest extends JavaScriptFactoryTest {
    NashornScriptFactory factory = new NashornScriptFactory();

    @Override
    protected JavaScriptFactory getFactory() {
        return factory;
    }

    @Test
    void shouldLockHostFunctionsOnTheGlobalObject() {
        CompiledScript check = factory.compile(Script.of("globals", """
            var global = this;
            return ['load', 'loadWithNewGlobal', 'readFully', 'readLine', 'print', 'echo', 'exit', 'quit', 'engine']
                .every(function (name) {
                    var property = Object.getOwnPropertyDescriptor(global, name);
                    return property && !property.writable && !property.configurable && typeof global[name] === 'undefined';
                });
            """));

        assertEquals(true, check.call());
        assertEquals(true, check.call(Map.of("load", "context value")));
    }

    @Test
    void shouldKeepBoundScriptsRestricted() {
        Api api = factory.bind(Script.of("bound", """
            var Integer = Java.type('java.lang.Integer');
            function add(a, b) { return Integer.sum(a, b); }
            function reduce() {
                return engine == null && typeof load === 'undefined' && typeof loadWithNewGlobal === 'undefined';
            }
            """), Api.class);

        assertEquals(3, api.add(1, 2));
        assertEquals(true, api.reduce(1, 2));
    }

    @Test
    void shouldKeepExposedHelpersWithRestrictedGlobals() {
        Script script = Script.of("helpers", """
            print('computing');
            return typeof load === 'undefined' && typeof loadWithNewGlobal === 'undefined'
                && max($recent(2, 3), 4) === 5;
            """);
        assertEquals(true, factory.compileExpose(script, TestExtend.class).call(new TestExtend()));
    }

    @Test
    void shouldKeepFunctionMetadataAndInvocation() {
        Script script = Script.of("functionApi", """
            function read() { return this.value; }
            var data = {value: 'ok'};
            return read.constructor.name === 'Function' && read.call(data) === 'ok'
                && read.apply(data, []) === 'ok' && read.bind(data)() === 'ok';
            """);
        assertEquals(true, factory.compile(script).call());
    }

    @Test
    void shouldKeepDynamicCodeInertAndAllowLocalNames() {
        assertNull(factory.compile(Script.of("noEval", "return this.eval('1');")).call());
        assertNull(factory.compile(Script.of("noFunction", "return this.Function('return 1')();")).call());
        assertEquals("ok", factory.compile(Script.of("local", "function load() { return 'ok'; } return load();")).call());
    }
}
