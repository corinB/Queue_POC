import com.sun.jdi.Bootstrap;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;

class AckGate {
    public static void main(String[] args) throws Exception {
        var connector = Bootstrap.virtualMachineManager().attachingConnectors().stream()
                .filter(candidate -> candidate.name().equals("com.sun.jdi.SocketAttach"))
                .findFirst().orElseThrow();
        var config = connector.defaultArguments();
        config.get("hostname").setValue("127.0.0.1");
        config.get("port").setValue(args[0]);
        var vm = connector.attach(config);
        var listener = vm.classesByName(args[1]).getFirst();
        var location = listener.locationsOfLine(Integer.parseInt(args[2])).getFirst();
        var breakpoint = vm.eventRequestManager().createBreakpointRequest(location);
        breakpoint.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        breakpoint.addCountFilter(1);
        breakpoint.enable();
        System.out.println("READY");
        boolean beforeAck = false;
        try {
            while (true) {
                var events = vm.eventQueue().remove();
                for (var event : events) {
                    if (event instanceof VMDisconnectEvent) return;
                    if (event instanceof BreakpointEvent) {
                        beforeAck = true;
                        System.out.println("BEFORE_ACK");
                    }
                }
                if (!beforeAck) events.resume();
            }
        } catch (VMDisconnectedException killed) {
            if (!beforeAck) throw killed;
        }
    }
}
