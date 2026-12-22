package se.lublin.humla.audio;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The Rust library binds its JNI exports by name ({@code Java_<package>_<class>_<method>}), with
 * no RegisterNatives. Every native a Java class declares must therefore have an export with
 * exactly that class's name, and the facades must declare none of their own. Reads the Rust
 * sources, so it needs neither the library nor a device.
 */
public class NativeBindingTest {
    private static final Pattern EXPORT = Pattern.compile("\\bfn\\s+(Java_se_lublin_[A-Za-z0-9_]+)\\s*[<(]");
    private static final Class<?>[] FACADES = {
            CodecNative.class, TxEngineNative.class, RxEngineNative.class,
            HardwareLedNative.class,
    };

    @Test
    public void everyNativeAudioMethodHasARustExport() throws IOException {
        assertBound(NativeAudio.class);
    }

    @Test
    public void everyLinkNativeMethodHasARustExport() throws IOException, ClassNotFoundException {
        assertBound(Class.forName("se.lublin.humla.net.LinkNative"));
    }

    @Test
    public void everyProbeNativeMethodHasARustExport() throws IOException, ClassNotFoundException {
        assertBound(Class.forName("se.lublin.humla.net.ProbeNative"));
    }

    @Test
    public void facadesDeclareNoNatives() {
        for (Class<?> facade : FACADES) {
            assertTrue(facade.getSimpleName() + " declares natives", nativeNames(facade).isEmpty());
        }
    }

    @Test
    public void nativeAudioExposesNoPublicNatives() {
        for (Method m : NativeAudio.class.getDeclaredMethods()) {
            if (Modifier.isNative(m.getModifiers())) {
                assertFalse(m.getName() + " is public", Modifier.isPublic(m.getModifiers()));
            }
        }
    }

    private static void assertBound(Class<?> cls) throws IOException {
        Set<String> natives = nativeNames(cls);
        assertFalse(cls.getSimpleName() + " declares no natives", natives.isEmpty());
        Set<String> exports = exportedMethods(cls);
        Set<String> missing = new TreeSet<>(natives);
        missing.removeAll(exports);
        assertEquals(cls.getName() + " natives without a Rust export", new TreeSet<String>(), missing);
    }

    private static Set<String> nativeNames(Class<?> cls) {
        Set<String> names = new TreeSet<>();
        for (Method m : cls.getDeclaredMethods()) {
            if (Modifier.isNative(m.getModifiers())) {
                names.add(m.getName());
            }
        }
        return names;
    }

    /** The method names of the exports bound to {@code cls} (JNI short names, no overloads). */
    private static Set<String> exportedMethods(Class<?> cls) throws IOException {
        String prefix = "Java_" + cls.getName().replace('.', '_') + "_";
        Set<String> methods = new TreeSet<>();
        for (File rs : rustSources()) {
            Matcher m = EXPORT.matcher(new String(Files.readAllBytes(rs.toPath()), StandardCharsets.UTF_8));
            while (m.find()) {
                String symbol = m.group(1);
                if (symbol.startsWith(prefix) && symbol.indexOf('_', prefix.length()) < 0) {
                    methods.add(symbol.substring(prefix.length()));
                }
            }
        }
        return methods;
    }

    private static List<File> rustSources() {
        // Gradle runs tests from client/humla; the native crates live in client/native.
        File root = new File("../native");
        if (!root.isDirectory()) {
            root = new File("native");
        }
        assertTrue("Rust sources not found from " + new File(".").getAbsolutePath(), root.isDirectory());
        List<File> out = new ArrayList<>();
        for (String crate : new String[]{"mumla-native", "ocb-aes128-rs"}) {
            collect(new File(new File(root, crate), "src"), out);
        }
        assertFalse("no Rust sources", out.isEmpty());
        return out;
    }

    private static void collect(File dir, List<File> out) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                collect(f, out);
            } else if (f.getName().endsWith(".rs")) {
                out.add(f);
            }
        }
    }
}
