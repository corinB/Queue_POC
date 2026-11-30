import com.sun.jdi.Bootstrap;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.request.EventRequest;

class ReleaseGate {
    public static void main(String[] args) throws Exception {
        var connector = Bootstrap.virtualMachineManager().attachingConnectors().stream()
                .filter(candidate -> candidate.name().equals("com.sun.jdi.SocketAttach"))
                .findFirst().orElseThrow();
        var config = connector.defaultArguments();
        config.get("hostname").setValue("127.0.0.1");
        config.get("port").setValue(args[0]);
        var vm = connector.attach(config);
        var type = vm.classesByName(
                "com.example.ticketing.availability.reservation.application.CheckoutReleaseRegistration").getFirst();
        var method = type.methodsByName("register",
                "(Lcom/example/ticketing/availability/reservation/application/CheckoutReleaseWork;)V").getFirst();
        var breakpoint = vm.eventRequestManager().createBreakpointRequest(method.location());
        breakpoint.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        breakpoint.addCountFilter(1);
        breakpoint.enable();
        System.out.println("READY");
        while (true) {
            var events = vm.eventQueue().remove();
            for (var event : events) {
                if (event instanceof BreakpointEvent) {
                    System.out.println("BEFORE_REDIS");
                    // Keep the whole target suspended until the verifier kills it.
                    awaitDisconnect(vm.eventQueue());
                    return;
                }
            }
            events.resume();
        }
    }

    private static void awaitDisconnect(EventQueue queue) throws InterruptedException {
        try {
            while (true) {
                for (var event : queue.remove()) {
                    if (event instanceof VMDisconnectEvent) {
                        return;
                    }
                }
            }
        } catch (VMDisconnectedException ignored) {
            // The verifier force-killed the target.
        }
    }
}
