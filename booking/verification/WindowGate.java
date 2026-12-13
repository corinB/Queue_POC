import com.sun.jdi.Bootstrap;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.request.EventRequest;

import java.io.BufferedReader;
import java.io.InputStreamReader;

class WindowGate {
    private static final String STORE = "com.example.ticketing.booking.admission.infrastructure.RedisAdmissionStore";

    public static void main(String[] args) throws Exception {
        var connector = Bootstrap.virtualMachineManager().attachingConnectors().stream()
                .filter(candidate -> candidate.name().equals("com.sun.jdi.SocketAttach"))
                .findFirst().orElseThrow();
        var config = connector.defaultArguments();
        config.get("hostname").setValue("127.0.0.1");
        config.get("port").setValue(args[0]);
        VirtualMachine vm = connector.attach(config);
        try {
            ReferenceType type = vm.classesByName(STORE).getFirst();
            var method = type.methodsByName("prepareBatch").getFirst();
            var breakpoint = vm.eventRequestManager().createBreakpointRequest(method.location());
            breakpoint.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            breakpoint.addCountFilter(1);
            breakpoint.enable();
            EventSet held = null;
            try (var commands = new BufferedReader(new InputStreamReader(System.in))) {
                System.out.println("READY");
                while (true) {
                    EventSet events = vm.eventQueue().remove(20);
                    if (events != null) {
                        for (var event : events) {
                            if (event instanceof BreakpointEvent hit) {
                                String thread = hit.thread().name();
                                // This fixture reaches the batch through the MVC worker or the WebFlux timer.
                                if (!thread.matches("http-nio-.*-exec-\\d+|parallel-\\d+")) {
                                    events.resume();
                                    throw new IllegalStateException("Unexpected batch thread: " + thread);
                                }
                                held = events;
                                System.out.println("BATCH " + thread);
                            }
                        }
                        if (held != events) events.resume();
                    }
                    if (commands.ready()) {
                        String command = commands.readLine();
                        if (command == null || "STOP".equals(command)) break;
                        if (!"RELEASE".equals(command) || held == null) throw new IllegalArgumentException(command);
                        held.resume();
                        held = null;
                    }
                }
            }
        } finally {
            vm.dispose();
        }
    }
}
