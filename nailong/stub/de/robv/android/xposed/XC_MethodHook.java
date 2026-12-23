package de.robv.android.xposed;
public abstract class XC_MethodHook {
    public static class Unhook {}
    public static class MethodHookParam {
        public Object thisObject; public Object[] args; private Object result; private boolean returnEarly;
        public Object getResult() { return result; }
        public void setResult(Object r) { result = r; returnEarly = true; }
        public boolean isReturnEarly() { return returnEarly; }
    }
    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam p) throws Throwable {}
}
