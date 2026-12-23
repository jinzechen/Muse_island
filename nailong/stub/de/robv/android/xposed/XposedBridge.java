package de.robv.android.xposed;
import java.lang.reflect.Member;
import java.util.Set;
public class XposedBridge {
    public static void log(String s) {}
    public static Set<XC_MethodHook.Unhook> hookMethod(Member m, XC_MethodHook h) { return null; }
}
