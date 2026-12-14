package smoketests;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.m2m.atl.emftvm.compiler.AtlToEmftvmCompiler;
import org.eclipse.m2m.atl.engine.compiler.CompileTimeError;
import com.yourorg.main.Main;
import com.yourorg.main.BpmnPreflight;

/** Shared EMF fixture helpers and CFG reference validators for integration tests. */
public final class TestSupport {
    public static Path root;
    public static int checks;

    private TestSupport() {}

    public static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    public static void set(EObject e, String name, Object value) {
        e.eSet(e.eClass().getEStructuralFeature(name), value);
    }

    @SuppressWarnings("unchecked")
    public static List<EObject> list(EObject e, String name) {
        return (List<EObject>) BpmnPreflight.get(e, name);
    }

    public static List<EObject> objects(Resource r, String name) {
        List<EObject> result = new ArrayList<>();
        r.getAllContents().forEachRemaining(e -> { if (BpmnPreflight.kind(e, name)) result.add(e); });
        return result;
    }

    public static EObject create(EPackage p, String type) {
        return p.getEFactoryInstance().create((EClass) p.getEClassifier(type));
    }

    public static class Fixture {
        public ResourceSet rs = Main.resourceSet(root);
        public Resource r;
        public EPackage p;
        public EObject process;

        public Fixture(String name) {
            r = rs.createResource(Main.uri(root.resolve(".build/" + name + ".bpmn.xmi")));
            p = rs.getPackageRegistry().getEPackage("http://www.omg.org/spec/BPMN/20100524/MODEL-XMI");
            EObject definitions = create(p, "Definitions");
            r.getContents().add(definitions);
            process = create(p, "Process");
            list(definitions, "rootElements").add(process);
        }

        public EObject node(String type, String id) {
            EObject n = create(p, type);
            set(n, "id", id);
            set(n, "name", id);
            list(process, "flowElements").add(n);
            if (type.equals("StartEvent")) set(n, "MaxNumber", 3);
            return n;
        }

        public EObject flow(EObject from, EObject to, String id) {
            EObject f = node("SequenceFlow", id);
            set(f, "sourceRef", from); set(f, "targetRef", to);
            if (!list(from, "outgoing").contains(f)) list(from, "outgoing").add(f);
            if (!list(to, "incoming").contains(f)) list(to, "incoming").add(f);
            return f;
        }

        public EObject expression(String text) {
            EObject e = create(p, "FormalExpression");
            set(e, "language", "JaamSim"); set(e, "JaamSimExpression", text);
            return e;
        }

        public String run(String name) throws Exception {
            r.save(Collections.emptyMap());
            Main.main(new String[]{r.getURI().toFileString(), ".build/" + name, root.toString(), "60"});
            return Files.readString(root.resolve(".build/" + name + ".cfg"));
        }
    }

    public static Fixture linear(String name, String taskType) {
        Fixture f = new Fixture(name);
        EObject start = f.node("StartEvent", "Start");
        EObject task = f.node(taskType, "Work");
        EObject end = f.node("EndEvent", "End");
        f.flow(start, task, "toWork"); f.flow(task, end, "toEnd");
        return f;
    }

    public static Fixture xor(String name) {
        Fixture f = new Fixture(name);
        EObject start = f.node("StartEvent", "Start");
        EObject gw = f.node("ExclusiveGateway", "Route");
        EObject end = f.node("EndEvent", "End");
        f.flow(start, gw, "in");
        EObject fallback = f.flow(gw, end, "defaultPath");
        EObject conditional = f.flow(gw, end, "conditionalPath");
        set(gw, "default", fallback);
        set(conditional, "conditionExpression", f.expression("this.NumberProcessed <= 2"));
        return f;
    }

    public static void rejects(Fixture f, String message) {
        try {
            BpmnPreflight.validateAndNormalize(f.r);
            throw new AssertionError("Accepted invalid fixture: " + message);
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains(message), expected.getMessage());
        }
    }

    public static void cfgReferences(String cfg) {
        HashSet<String> declared = new HashSet<>();
        declared.add("Simulation");
        var definitions = Pattern.compile("(?m)^Define \\w+ \\{ ([^}]+) }").matcher(cfg);
        while (definitions.find()) {
            for (String n : definitions.group(1).trim().split("\\s+")) {
                check(declared.add(n), "Duplicate CFG name " + n);
            }
        }
        var references = Pattern.compile("(?m)^\\S+ (?:NextComponent|NextComponentList|WaitQueue|PrototypeEntity|PrototypeEntityContainer|ContainerQueue|NextForContainers|RenegeDestination|ResourcePool|ResourceList|ImmediateMaintenanceList|ForcedMaintenanceList|TargetComponentList|WaitQueueList|TargetSignalThreshold|OperatingThresholdList|List|TimeSeries|ExpectedArrivals|IntervalWorkingEntity) \\{ ([^}]+) }").matcher(cfg);
        while (references.find()) {
            for (String n : references.group(1).trim().split("\\s+")) {
                check(declared.contains(n), "Missing CFG declaration " + n);
            }
        }
        var distRefs = Pattern.compile("(?m)^\\S+ (?:ServiceTime|InterArrivalTime|FirstArrivalTime|TravelTime|Duration|RenegeTime|FirstDowntime|Interval) \\{ ([A-Za-z_][A-Za-z0-9_.]*) }").matcher(cfg);
        while (distRefs.find()) {
            check(declared.contains(distRefs.group(1)), "Missing distribution CFG declaration " + distRefs.group(1));
        }
    }

    public static EObject addNodeTo(Fixture f, EObject proc, String type, String id) {
        return addNodeTo(f, proc, type, id, false);
    }

    public static EObject addNodeTo(Fixture f, EObject proc, String type, String id, boolean msgStart) {
        EObject n = create(f.p, type);
        set(n, "id", id);
        set(n, "name", id);
        list(proc, "flowElements").add(n);
        if (type.equals("StartEvent") && msgStart) {
            list(n, "eventDefinitions").add(create(f.p, "MessageEventDefinition"));
        } else if (type.equals("StartEvent")) {
            set(n, "MaxNumber", 3);
        }
        return n;
    }

    public static EObject addFlowTo(Fixture f, EObject proc, EObject from, EObject to, String id) {
        EObject sf = addNodeTo(f, proc, "SequenceFlow", id);
        set(sf, "sourceRef", from); set(sf, "targetRef", to);
        list(from, "outgoing").add(sf);
        list(to, "incoming").add(sf);
        return sf;
    }

    public static void compileRules(Path repoRoot) throws Exception {
        try (InputStream in = Files.newInputStream(repoRoot.resolve("com.yourorg.atl/Rules/Rules.atl"))) {
            CompileTimeError[] problems = new AtlToEmftvmCompiler().compile(in,
                repoRoot.resolve("com.yourorg.atl/Rules/Rules.emftvm").toString());
            for (CompileTimeError p : problems) {
                System.out.println(p.getSeverity() + " " + p.getLocation() + ": " + p.getDescription());
                check(!"error".equalsIgnoreCase(p.getSeverity()), "ATL compilation failed");
            }
        }
    }
}
