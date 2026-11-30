import com.sun.jdi.Bootstrap;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.request.EventRequest;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Map;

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
            for (int index = 1; index < args.length; index++) {
                var method = type.methodsByName(args[index]).getFirst();
                var breakpoint = vm.eventRequestManager().createBreakpointRequest(method.location());
                breakpoint.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                breakpoint.addCountFilter(1);
                breakpoint.enable();
            }
            Map<String, EventSet> held = new HashMap<>();
            try (var commands = new BufferedReader(new InputStreamReader(System.in))) {
                System.out.println("READY");
                while (true) {
                    EventSet events = vm.eventQueue().remove(20);
                    if (events != null) {
                        for (var event : events) {
                            if (event instanceof BreakpointEvent hit) {
                                String method = hit.location().method().name();
                                held.put(method, events);
                                System.out.println(method);
                            }
                        }
                        if (!held.containsValue(events)) events.resume();
                    }
                    if (commands.ready()) {
                        String command = commands.readLine();
                        if ("STOP".equals(command)) break;
                        held.remove(command).resume();
                    }
                }
            }
        } finally {
            vm.dispose();
        }
    }
}
