import java.nio.file.Path;
import smoketests.*;

/** Standalone integration test coordinator; fixtures/output live only in .build. */
public class TransformationSmokeTest {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        TestSupport.root = root;
        TestSupport.checks = 0;
        TestSupport.compileRules(root);
        BaselineSliceTests.run(root);
        Slice1DistributionsTests.run(root);
        Slice2ResourcesTests.run(root);
        Slice3ParallelSubModelTests.run(root);
        Slice4DataBatchingTests.run(root);
        Slice5PoolsLanesGuiTests.run(root);
        System.out.println("PASS: " + TestSupport.checks + " assertions; Xtend/Java/EMFTVM compilation, examples, topology, subtypes, XOR, timers, distributions, events, resources, downtime, parallel, signals, submodels, data, batching, observability, artifacts, pools, lanes, names and rejection checks");
    }
}
