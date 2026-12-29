import java.util.concurrent.Semaphore;

class OpenLoopTest {
    public static void main(String[] args) {
        var guard = new OpenLoop.CapacityGuard(10, 400);
        assert !guard.stopBefore(4000);
        for (int i = 0; i < 400; i++) guard.admitted();
        assert !guard.stopBefore(8000); // equality resets the streak
        assert !guard.stopBefore(12000);
        assert guard.stopBefore(16000);
        var disabled = new OpenLoop.CapacityGuard(0, 400);
        assert !disabled.stopBefore(4000) && !disabled.stopBefore(8000);
        var window = new OpenLoop.Window();
        var slot = new Semaphore(1);
        assert !window.admit(100_000_001L, slot);
        assert slot.availablePermits() == 1;
        assert window.admit(100_000_000L, slot);
        assert !window.admit(0, slot);
        assert !window.admit(200_000_000L, slot);
        assert window.offered == 4 && window.late == 2 && window.saturated == 1;
        window.posted.increment();
        assert window.json(0).contains("\"posted\":1");
        assert new OpenLoop.Window().json(0).contains("\"p95_http_ms\":-1");
    }
}
