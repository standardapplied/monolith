import org.junit.platform.launcher.*;
import org.junit.platform.launcher.core.*;
import org.junit.platform.launcher.listeners.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
public class RunOne {
  public static void main(String[] args) throws Exception {
    var request = LauncherDiscoveryRequestBuilder.request().selectors(selectClass(Class.forName(args[0]))).build();
    var listener = new SummaryGeneratingListener();
    LauncherFactory.create().execute(request, listener);
    listener.getSummary().printTo(new java.io.PrintWriter(System.out));
    listener.getSummary().printFailuresTo(new java.io.PrintWriter(System.out), 12);
  }
}
