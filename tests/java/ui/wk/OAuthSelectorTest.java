package ui.wk;

import ui.objc.ObjC;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicLong;

public final class OAuthSelectorTest {
    private static final AtomicLong POLICY = new AtomicLong(-1);
    public static void completion(MemorySegment block, long value) { POLICY.set(value); }

    public static void main(String[] args) throws Throwable {
        require(FFMWKWebView.navigationPolicyForURL("https://appleid.apple.com", true) == 3,
                "popup web navigation lost app-link suppression");
        require(FFMWKWebView.navigationPolicyForURL("music://example", true) == 0,
                "native app scheme not cancelled");
        require(FFMWKWebView.navigationPolicyForURL("custom://example", true) == 1,
                "custom scheme policy wrong");
        MemorySegment controller = ObjC.allocInit(FFMWKWebView.delegateClass());
        require(ObjC.callBool(controller, "respondsToSelector:", ObjC.sel(
                "_webView:decidePolicyForSOAuthorizationLoadWithCurrentPolicy:forExtension:completionHandler:")),
                "AppSSO selector not registered");
        MemorySegment block = ObjC.transientBlock(
                ObjC.staticHandle(OAuthSelectorTest.class, "completion",
                        MethodType.methodType(void.class, MemorySegment.class, long.class)),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        FFMWKWebView.soAuthorizationIgnore(MemorySegment.NULL, MemorySegment.NULL, 0,
                MemorySegment.NULL, block);
        require(POLICY.get() == 1, "AppSSO did not return Ignore");
        ObjC.closeBlock(block);
        ObjC.callVoid(controller, "release");
        System.out.println("OAuth selector/policy passed: AppSSO Ignore + app-link suppression + completion");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
