package io.github.leekin2.xapps.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.Test;

/** Unit tests for PluginLoaders reflection helpers across HyperOS 2 and HyperOS 4 layouts. */
public class PluginLoadersTest {

    @SuppressWarnings("unused")
    private static final class HyperOs4Factory {
        ClassLoader createClassLoader() { return null; }
        Object createPlugin() { return null; }
        Object createPluginContext() { return null; }
        void other() { }
    }

    @SuppressWarnings("unused")
    private static abstract class HyperOs2Factory {
        private final Supplier<ClassLoader> mClassLoaderFactory;
        HyperOs2Factory(Supplier<ClassLoader> supplier) { this.mClassLoaderFactory = supplier; }
        Object createPlugin() { return null; }
        Object createPluginContext() { return null; }
        abstract Object createPlugin(int ignored);
    }

    @SuppressWarnings("unused")
    private static final class ConcreteHyperOs2Factory extends HyperOs2Factory {
        ConcreteHyperOs2Factory(Supplier<ClassLoader> supplier) { super(supplier); }
        @Override Object createPlugin(int ignored) { return null; }
    }

    @SuppressWarnings("unused")
    private static final class RenamedSupplierFactory {
        private final Supplier<ClassLoader> renamedLoader;
        RenamedSupplierFactory(Supplier<ClassLoader> supplier) { this.renamedLoader = supplier; }
    }

    @SuppressWarnings("unused")
    private static final class AmbiguousSupplierFactory {
        private final Supplier<ClassLoader> first;
        private final Supplier<ClassLoader> second;
        AmbiguousSupplierFactory(Supplier<ClassLoader> a, Supplier<ClassLoader> b) {
            this.first = a;
            this.second = b;
        }
    }

    @SuppressWarnings("unused")
    private static final class NonLoaderSupplierFactory {
        private final Supplier<Object> mClassLoaderFactory = () -> "not-a-loader";
    }

    @SuppressWarnings("unused")
    private static final class FakeContext {
        private final ClassLoader loader;
        FakeContext(ClassLoader loader) { this.loader = loader; }
        public ClassLoader getClassLoader() { return loader; }
    }

    @SuppressWarnings("unused")
    private static final class FakePluginData {
        private final FakeContext context;
        FakePluginData(FakeContext context) { this.context = context; }
    }

    @SuppressWarnings("unused")
    private static final class HyperOs4Instance {
        private final FakePluginData pluginData;
        HyperOs4Instance(FakePluginData data) { this.pluginData = data; }
    }

    @SuppressWarnings("unused")
    private static final class HyperOs2Instance {
        private final FakeContext mPluginContext;
        HyperOs2Instance(FakeContext context) { this.mPluginContext = context; }
    }

    @Test
    public void createClassLoaderAndUsersMatchFactoryLayouts() {
        Method create = PluginLoaders.createClassLoader(HyperOs4Factory.class);
        assertNotNull(create);
        assertEquals("createClassLoader", create.getName());
        assertNull(PluginLoaders.createClassLoader(HyperOs2Factory.class));
        assertNull(PluginLoaders.createClassLoader(null));

        List<Method> users = PluginLoaders.users(HyperOs2Factory.class);
        Set<String> names = users.stream().map(Method::getName).collect(Collectors.toSet());
        assertEquals(Set.of("createPlugin", "createPluginContext"), names);
        assertEquals(2, users.size());
        assertTrue(PluginLoaders.users(null).isEmpty());
    }

    @Test
    public void ofFactoryResolvesNamedAndSoleSupplierAndHandlesFailures() {
        ClassLoader expected = new ClassLoader(null) { };
        assertSame(expected, PluginLoaders.ofFactory(new ConcreteHyperOs2Factory(() -> expected)));
        assertSame(expected, PluginLoaders.ofFactory(new RenamedSupplierFactory(() -> expected)));
        assertNull(PluginLoaders.ofFactory(new AmbiguousSupplierFactory(() -> expected, () -> expected)));
        assertNull(PluginLoaders.ofFactory(new NonLoaderSupplierFactory()));
        assertNull(PluginLoaders.ofFactory(new ConcreteHyperOs2Factory(() -> {
            throw new IllegalStateException("boom");
        })));
        assertNull(PluginLoaders.ofFactory(new HyperOs4Factory()));
        assertNull(PluginLoaders.ofFactory(null));
    }

    @Test
    public void ofInstanceSupportsHyperOs4AndHyperOs2Layouts() {
        ClassLoader loader4 = new ClassLoader(null) { };
        ClassLoader loader2 = new ClassLoader(null) { };

        HyperOs4Instance inst4 = new HyperOs4Instance(new FakePluginData(new FakeContext(loader4)));
        assertSame(loader4, PluginLoaders.ofInstance(inst4));

        HyperOs2Instance inst2 = new HyperOs2Instance(new FakeContext(loader2));
        assertSame(loader2, PluginLoaders.ofInstance(inst2));

        assertNull(PluginLoaders.ofInstance(new HyperOs2Instance(null)));
        assertNull(PluginLoaders.ofInstance(new HyperOs4Instance(null)));
        assertNull(PluginLoaders.ofInstance(new HyperOs4Instance(new FakePluginData(null))));
        assertNull(PluginLoaders.ofInstance(null));
        assertTrue(PluginLoaders.caches(null).isEmpty());
    }
}
