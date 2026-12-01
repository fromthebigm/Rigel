package ui.wk;

import config.SitePermissions;
import ui.objc.ObjC;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicInteger;

public final class PermissionDecisionTest {
    private static final AtomicInteger DECISION = new AtomicInteger(-1);
    public static void decision(MemorySegment block, long value) { DECISION.set((int) value); }

    public static void main(String[] args) throws Throwable {
        SitePermissions.clearAll();
        MemorySegment originClass = ObjC.createClass("RigelTestOrigin", "NSObject");
        ObjC.addMethod(originClass, "protocol",
                ObjC.staticHandle(PermissionDecisionTest.class, "protocol",
                        MethodType.methodType(MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "@@:");
        ObjC.addMethod(originClass, "host",
                ObjC.staticHandle(PermissionDecisionTest.class, "host",
                        MethodType.methodType(MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "@@:");
        ObjC.addMethod(originClass, "port",
                ObjC.staticHandle(PermissionDecisionTest.class, "port",
                        MethodType.methodType(long.class, MemorySegment.class, MemorySegment.class)),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "q@:");
        ObjC.registerClass(originClass);
        MemorySegment origin = ObjC.allocInit(originClass);
        SitePermissions.set("https://example.com", false);
        MemorySegment block = ObjC.transientBlock(
                ObjC.staticHandle(PermissionDecisionTest.class, "decision",
                        MethodType.methodType(void.class, MemorySegment.class, long.class)),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        FFMWKWebView.requestMediaCapture(MemorySegment.NULL, MemorySegment.NULL, origin, block);
        require(DECISION.get() == 0, "stored deny did not invoke deny completion");
        SitePermissions.set("https://example.com", true);
        DECISION.set(-1);
        FFMWKWebView.requestMediaCapture(MemorySegment.NULL, MemorySegment.NULL, origin, block);
        require(DECISION.get() == 1 || systemDenied(), "stored allow did not invoke allow completion");
        ObjC.closeBlock(block);
        SitePermissions.clearAll();
        System.out.println("Native permission completion passed: stored deny/allow decision blocks");
    }

    private static boolean systemDenied() {
        MemorySegment video = ObjC.nsString("vide"), audio = ObjC.nsString("soun");
        int v = ObjC.callInt(ObjC.cls("AVCaptureDevice"), "authorizationStatusForMediaType:", video);
        int a = ObjC.callInt(ObjC.cls("AVCaptureDevice"), "authorizationStatusForMediaType:", audio);
        return (v == 1 || v == 2) && (a == 1 || a == 2);
    }

    public static MemorySegment protocol(MemorySegment self, MemorySegment cmd) { return ObjC.nsString("https"); }
    public static MemorySegment host(MemorySegment self, MemorySegment cmd) { return ObjC.nsString("example.com"); }
    public static long port(MemorySegment self, MemorySegment cmd) { return 443; }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
