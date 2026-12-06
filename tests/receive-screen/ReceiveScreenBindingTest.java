package io.github.leekin2.xnotify;

/** Real compatibility cases: the separate registration and unregistration methods on MiLink 18.2.4. */
public final class ReceiveScreenBindingTest {
    interface Listener { }
    static class Legacy { public void o(Listener listener) { } }
    static class Current { private void o(Listener listener) { } public void w(Listener listener) { } }
    static class Wrong { public static void o(Listener listener) { } public boolean p(Listener listener) { return true; } }
    abstract static class AbstractModel { public abstract void o(Listener listener); }
    static class NonVoidModel { public int o(Listener listener) { return 0; } }
    static class GenericBase<T> { public void o(T listener) { } }
    static class BridgeSub extends GenericBase<Listener> { @Override public void o(Listener listener) { } }

    public static void main(String[] args) throws Exception {
        check(ReceiveScreenBinding.register(Legacy.class, Listener.class).getName().equals("o"));
        check(ReceiveScreenBinding.register(Current.class, Listener.class).getName().equals("o"));
        check(ReceiveScreenBinding.register(BridgeSub.class, Listener.class).getName().equals("o"));
        // Fail closed when the register method does not match the verified contract.
        for (Class<?> type : new Class<?>[]{Wrong.class, AbstractModel.class, NonVoidModel.class}) {
            expectRejected(type, Listener.class);
        }
        // Compiler-generated synthetic bridge method o(Object) must not be accepted as a register target.
        expectRejected(BridgeSub.class, Object.class);
        // Null inputs must fail closed with NoSuchMethodException rather than NullPointerException.
        expectRejected(null, Listener.class);
        expectRejected(Legacy.class, null);
        System.out.println("Receive screen compatibility cases passed");
    }

    private static void expectRejected(Class<?> model, Class<?> listener) {
        try {
            ReceiveScreenBinding.register(model, listener);
            throw new AssertionError("Expected rejection for " + model + " / " + listener);
        } catch (NoSuchMethodException expected) { }
    }

    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
