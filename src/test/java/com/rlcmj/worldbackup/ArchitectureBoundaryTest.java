package com.rlcmj.worldbackup;

import org.junit.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Bytecode-level architectural boundary test ensuring the production package graph remains
 * strictly acyclic and free of reverse/client layering leaks.
 */
public class ArchitectureBoundaryTest {
    private static final String ROOT_PREFIX = "com/rlcmj/worldbackup/";

    @Test
    public void packageDependencyGraphIsAcyclicAndRespectsLayerBoundaries() throws Exception {
        Path classesRoot = Paths.get("build/classes/java/main/com/rlcmj/worldbackup")
            .toAbsolutePath().normalize();
        assertTrue("Expected compiled main classes at " + classesRoot, Files.isDirectory(classesRoot));

        Map<String, Set<String>> packageEdges = new TreeMap<>();
        List<String> violations = new ArrayList<>();

        try (Stream<Path> files = Files.walk(classesRoot)) {
            List<Path> classFiles = new ArrayList<>();
            files.filter(p -> p.toString().endsWith(".class")).forEach(classFiles::add);
            assertFalse("No compiled production classes found", classFiles.isEmpty());

            for (Path classFile : classFiles) {
                Set<String> referencedTypes = readReferencedInternalNames(classFile);
                String classInternal = ROOT_PREFIX + classesRoot.relativize(classFile).toString()
                    .replace('\\', '/').replaceAll("\\.class$", "");
                String sourcePkg = subpackageOf(classInternal);
                packageEdges.computeIfAbsent(sourcePkg, k -> new TreeSet<>());

                for (String target : referencedTypes) {
                    if (target.startsWith(ROOT_PREFIX)) {
                        String targetPkg = subpackageOf(target);
                        if (!sourcePkg.equals(targetPkg)) {
                            packageEdges.get(sourcePkg).add(targetPkg);
                            checkInternalRule(sourcePkg, targetPkg, classInternal, target, violations);
                        }
                    } else {
                        checkExternalRule(sourcePkg, classInternal, target, violations);
                    }
                }
            }
        }

        assertTrue("Architectural boundary violations:\n" + String.join("\n", violations),
            violations.isEmpty());
        assertAcyclic(packageEdges);
    }

    private static void checkInternalRule(String sourcePkg, String targetPkg,
            String sourceClass, String targetClass, List<String> violations) {
        Map<String, Set<String>> allowed = new HashMap<>();
        allowed.put("core", Collections.emptySet());
        allowed.put("progress", Collections.emptySet());
        allowed.put("config", Collections.singleton("core"));
        allowed.put("storage", new HashSet<>(Arrays.asList("core", "progress", "config")));
        allowed.put("runtime", new HashSet<>(Arrays.asList("core", "progress", "config", "storage")));
        allowed.put("client", new HashSet<>(Arrays.asList("core", "progress", "config", "storage", "runtime")));
        allowed.put("<root>", new HashSet<>(Arrays.asList("core", "progress", "config", "storage", "runtime", "client")));

        Set<String> permitted = allowed.get(sourcePkg);
        if (permitted == null || !permitted.contains(targetPkg)) {
            violations.add(sourceClass + " (" + sourcePkg + ") must not depend on "
                + targetClass + " (" + targetPkg + ")");
        }
    }

    private static void checkExternalRule(String sourcePkg, String sourceClass,
            String targetClass, List<String> violations) {
        if (("core".equals(sourcePkg) || "progress".equals(sourcePkg))
                && (targetClass.startsWith("net/minecraft/") || targetClass.startsWith("net/minecraftforge/"))) {
            violations.add(sourceClass + " (" + sourcePkg + ") must remain Minecraft/Forge-free: " + targetClass);
        }
        if (("storage".equals(sourcePkg) || "runtime".equals(sourcePkg))
                && targetClass.startsWith("net/minecraft/client/")) {
            violations.add(sourceClass + " (" + sourcePkg + ") must not depend on Minecraft client: " + targetClass);
        }
    }

    private static void assertAcyclic(Map<String, Set<String>> edges) {
        Map<String, Integer> state = new HashMap<>(); // 0=unvisited, 1=visiting, 2=visited
        for (String node : edges.keySet()) {
            dfs(node, edges, state, new ArrayList<>());
        }
    }

    private static void dfs(String node, Map<String, Set<String>> edges,
            Map<String, Integer> state, List<String> path) {
        Integer current = state.get(node);
        if (current != null && current == 2) return;
        if (current != null && current == 1) {
            throw new AssertionError("Package dependency cycle detected: " + path + " -> " + node);
        }
        state.put(node, 1);
        path.add(node);
        for (String next : edges.getOrDefault(node, Collections.emptySet())) {
            dfs(next, edges, state, path);
        }
        path.remove(path.size() - 1);
        state.put(node, 2);
    }

    private static String subpackageOf(String internalName) {
        String remainder = internalName.substring(ROOT_PREFIX.length());
        int slash = remainder.indexOf('/');
        return slash < 0 ? "<root>" : remainder.substring(0, slash);
    }

    private static Set<String> readReferencedInternalNames(Path classFile) throws IOException {
        Set<String> refs = new HashSet<>();
        try (InputStream in = Files.newInputStream(classFile)) {
            ClassReader reader = new ClassReader(in);
            reader.accept(new ClassVisitor(Opcodes.ASM5) {
                private void addInternal(String name) {
                    if (name == null) return;
                    if (name.startsWith("[")) {
                        addType(Type.getType(name));
                    } else {
                        refs.add(name);
                    }
                }

                private void addType(Type type) {
                    if (type == null) return;
                    if (type.getSort() == Type.ARRAY) {
                        addType(type.getElementType());
                    } else if (type.getSort() == Type.OBJECT) {
                        refs.add(type.getInternalName());
                    } else if (type.getSort() == Type.METHOD) {
                        addType(type.getReturnType());
                        for (Type arg : type.getArgumentTypes()) addType(arg);
                    }
                }

                @Override
                public void visit(int version, int access, String name, String signature,
                        String superName, String[] interfaces) {
                    addInternal(superName);
                    if (interfaces != null) {
                        for (String iface : interfaces) addInternal(iface);
                    }
                }

                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    addType(Type.getType(desc));
                    return null;
                }

                @Override
                public FieldVisitor visitField(int access, String name, String desc,
                        String signature, Object value) {
                    addType(Type.getType(desc));
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String desc,
                        String signature, String[] exceptions) {
                    addType(Type.getMethodType(desc));
                    if (exceptions != null) {
                        for (String ex : exceptions) addInternal(ex);
                    }
                    return new MethodVisitor(Opcodes.ASM5) {
                        @Override public void visitTypeInsn(int opcode, String type) { addInternal(type); }
                        @Override public void visitFieldInsn(int opcode, String owner, String n, String d) {
                            addInternal(owner); addType(Type.getType(d));
                        }
                        @Override public void visitMethodInsn(int opcode, String owner, String n, String d, boolean itf) {
                            addInternal(owner); addType(Type.getMethodType(d));
                        }
                        @Override public void visitInvokeDynamicInsn(String n, String d, Handle bsm, Object... args) {
                            addType(Type.getMethodType(d));
                            if (bsm != null) addInternal(bsm.getOwner());
                            for (Object arg : args) {
                                if (arg instanceof Type) addType((Type) arg);
                                else if (arg instanceof Handle) addInternal(((Handle) arg).getOwner());
                            }
                        }
                        @Override public void visitLdcInsn(Object cst) {
                            if (cst instanceof Type) addType((Type) cst);
                        }
                        @Override public void visitMultiANewArrayInsn(String d, int dims) { addType(Type.getType(d)); }
                        @Override public void visitTryCatchBlock(Label s, Label e, Label h, String type) {
                            addInternal(type);
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        return refs;
    }
}
