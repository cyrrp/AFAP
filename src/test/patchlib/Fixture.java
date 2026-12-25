package fixture;

import patchlib.api.context.AfterContext;
import patchlib.api.match.ClassMatch;
import patchlib.api.match.MethodMatch;
import patchlib.api.patch.After;
import patchlib.api.patch.Patch;

public final class Fixture {
    public interface Target {}

    public static class Known implements Target {
        public static Object state, logger, handles;
        public static Class<?> proxy;
        private static int initial = 40;
        public int value() { return initial; }
    }

    public static class BadConstant implements Target {
        public final float size = 50f;
        public int value() { return 11; }
    }

    public static class Rejected implements Target {
        public int value() { return 12; }
    }

    public static class InvalidFormat implements Target {
        public int value() { return 13; }
    }

    public static class ChangedSchema implements Target {
        public int value() { return 14; }
    }

    public static class FutureVersion implements Target {
        public int value() { return 15; }
    }

    public static class MissingParent implements Target {
        public int value() { return 16; }
    }

    public static class Late implements Target {
        public int value() { return 50; }
    }

    @Patch(target = @ClassMatch(typeName = "fixture.Optional"))
    public static class OptionalHooks {
        @After(target = @MethodMatch(methodName = "value"))
        public static void add(AfterContext context) {}
    }

    @Patch(target = @ClassMatch(subtype = Target.class))
    public static class Hooks {
        @After(target = @MethodMatch(methodName = "value"))
        public static void add(AfterContext context) {
            context.setReturnValue((int) context.getReturnValue() + 2);
        }
    }

    @Patch(target = @ClassMatch(typeName = "io.github.cyrrp.afap.PatchLibTest$SystemTarget"))
    public static class SystemHooks {
        @After(target = @MethodMatch(methodName = "value"))
        public static void add(AfterContext context) {
            context.setReturnValue((int) context.getReturnValue() + 1);
        }
    }
}
