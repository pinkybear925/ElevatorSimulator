import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

public class Main {
    public static void main(String[] args) throws InterruptedException {
        Scanner in = new Scanner(System.in);
        int floors = readInt(in, "Количество этажей (2+): ", 2, 200);
        int elevatorCount = readInt(in, "Количество лифтов (1+): ", 1, 20);
        int capacity = readInt(in, "Грузоподъёмность одного лифта (кг): ", 1, 10000);
        int passengerCount = readInt(in, "Количество пассажиров: ", 1, 10000);
        int minDelay = readInt(in, "Минимальный интервал вызовов (мс): ", 0, 60000);
        int maxDelay = readInt(in, "Максимальный интервал вызовов (мс): ", minDelay, 60000);
        int floorDelay = readInt(in, "Время движения на этаж (мс): ", 1, 10000);
        int doorDelay = readInt(in, "Время открытия/закрытия дверей (мс): ", 0, 10000);

        Building building = new Building(floors, elevatorCount, capacity,
                floorDelay, doorDelay);
        building.start();

        Random random = new Random();
        System.out.println("\nГенерация пассажиров началась...\n");
        for (int i = 1; i <= passengerCount; i++) {
            int from = random.nextInt(floors) + 1;
            int to;
            do { to = random.nextInt(floors) + 1; } while (to == from);
            // Вес отдельного пассажира не превышает грузоподъёмность кабины.
            int weight = 40 + random.nextInt(Math.max(1, Math.min(101, capacity - 39)));
            Passenger p = new Passenger(i, from, to, weight);
            building.getDispatcher().submit(p);
            if (i < passengerCount && maxDelay > 0) {
                int delay = minDelay == maxDelay ? minDelay
                        : minDelay + random.nextInt(maxDelay - minDelay + 1);
                Thread.sleep(delay);
            }
        }

        building.finish();
        building.printReport();
        in.close();
    }

    private static int readInt(Scanner in, String prompt, int min, int max) {
        while (true) {
            System.out.print(prompt);
            if (!in.hasNextInt()) {
                System.out.println("Введите целое число.");
                in.next();
                continue;
            }
            int value = in.nextInt();
            if (value >= min && value <= max) return value;
            System.out.printf("Значение должно быть от %d до %d.%n", min, max);
        }
    }
}

enum Direction {
    UP, DOWN;
    static Direction between(int from, int to) {
        return to > from ? UP : DOWN;
    }
}

enum ElevatorState {
    IDLE, MOVING_UP, MOVING_DOWN, DOORS_OPEN
}

final class Passenger {
    private final int id, from, to, weight;
    private final long createdAtNanos;

    Passenger(int id, int from, int to, int weight) {
        this.id = id;
        this.from = from;
        this.to = to;
        this.weight = weight;
        this.createdAtNanos = System.nanoTime();
    }
    int id() { return id; }
    int from() { return from; }
    int to() { return to; }
    int weight() { return weight; }
    Direction direction() { return Direction.between(from, to); }
    long waitingMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - createdAtNanos);
    }
}

final class Building {
    private final List<Elevator> elevators = new ArrayList<>();
    private final Dispatcher dispatcher;

    Building(int floors, int count, int capacity, int floorDelay, int doorDelay) {
        for (int i = 1; i <= count; i++) {
            elevators.add(new Elevator(i, floors, capacity, floorDelay, doorDelay));
        }
        dispatcher = new Dispatcher(elevators);
    }

    void start() { elevators.forEach(Thread::start); }
    Dispatcher getDispatcher() { return dispatcher; }

    void finish() throws InterruptedException {
        dispatcher.stopAccepting();
        for (Elevator elevator : elevators) elevator.stopAfterQueue();
        for (Elevator elevator : elevators) elevator.join();
    }

    void printReport() {
        int served = 0, rejected = 0;
        long totalWait = 0, maxWait = 0;
        System.out.println("\n================ ИТОГОВЫЙ ОТЧЁТ ================");
        for (Elevator e : elevators) {
            Elevator.Stats s = e.stats();
            served += s.served;
            rejected += s.rejected;
            totalWait += s.totalWaitMillis;
            maxWait = Math.max(maxWait, s.maxWaitMillis);
            System.out.printf("Лифт %d: перевезено пассажиров: %d, отказов по весу: %d, этаж сейчас: %d%n",
                    e.elevatorNumber(), s.served, s.rejected, e.currentFloor());
        }
        System.out.println("------------------------------------------------");
        System.out.println("Всего перевезено: " + served);
        System.out.println("Отказов по грузоподъёмности: " + rejected);
        if (served > 0) {
            System.out.printf("Среднее ожидание: %.2f сек.%n", totalWait / 1000.0 / served);
            System.out.printf("Максимальное ожидание: %.2f сек.%n", maxWait / 1000.0);
        } else {
            System.out.println("Нет завершённых поездок.");
        }
        System.out.println("================================================");
    }
}

final class Dispatcher {
    private final List<Elevator> elevators;
    private boolean accepting = true;

    Dispatcher(List<Elevator> elevators) { this.elevators = elevators; }

    public synchronized void submit(Passenger passenger) {
        if (!accepting) throw new IllegalStateException("Приём запросов завершён");
        Elevator best = elevators.stream()
                .min(Comparator.comparingInt(e -> e.estimateCost(passenger)))
                .orElseThrow();
        best.enqueue(passenger);
        System.out.printf("[ДИСПЕТЧЕР] Пассажир %d: %d -> %d, %d кг; назначен лифт %d%n",
                passenger.id(), passenger.from(), passenger.to(), passenger.weight(),
                best.elevatorNumber());
    }

    synchronized void stopAccepting() { accepting = false; }
}

final class Elevator extends Thread {
    private final int number, floors, capacity, floorDelay, doorDelay;
    private final BlockingQueue<Passenger> queue = new LinkedBlockingQueue<>();
    private final List<Passenger> onboard = new ArrayList<>();
    private final LongAdder totalWait = new LongAdder();
    private volatile boolean acceptingWork = true;
    private volatile int floor = 1;
    private volatile ElevatorState state = ElevatorState.IDLE;
    private int currentWeight;
    private int served, rejected;
    private long maxWait;

    Elevator(int number, int floors, int capacity, int floorDelay, int doorDelay) {
        super("Elevator-" + number);
        this.number = number;
        this.floors = floors;
        this.capacity = capacity;
        this.floorDelay = floorDelay;
        this.doorDelay = doorDelay;
    }

    int elevatorNumber() { return number; }
    int currentFloor() { return floor; }
    void enqueue(Passenger p) { queue.offer(p); }

    // Оценка учитывает расстояние, очередь и направление текущего движения.
    int estimateCost(Passenger p) {
        int distance = Math.abs(floor - p.from());
        int queuePenalty = queue.size() * 3 + onboard.size() * 2;
        int directionPenalty = 0;
        if (state == ElevatorState.MOVING_UP && p.from() < floor) directionPenalty = 5;
        if (state == ElevatorState.MOVING_DOWN && p.from() > floor) directionPenalty = 5;
        int loadPenalty = currentWeight * 5 / Math.max(1, capacity);
        return distance + queuePenalty + directionPenalty + loadPenalty;
    }

    @Override public void run() {
        while (acceptingWork || !queue.isEmpty() || !onboard.isEmpty()) {
            try {
                Passenger first = queue.poll(150, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                serveRoute(first);
            } catch (InterruptedException ex) {
                if (!acceptingWork) break;
            }
        }
        state = ElevatorState.IDLE;
        log("завершил работу");
    }

    private void serveRoute(Passenger first) throws InterruptedException {
        moveTo(first.from());
        openDoors();
        if (!tryBoard(first)) {
            rejected++;
            log("пассажир " + first.id() + " не помещается по весу");
            closeDoors();
            return;
        }
        Direction direction = first.direction();
        int routeEnd = first.to();
        closeDoors();

        while (floor != routeEnd) {
            moveOneFloor(direction);
            openDoors();
            dropOffAtCurrentFloor();
            // Забираем попутных пассажиров, уже назначенных этому лифту.
            boardCompatiblePassengers(direction, routeEnd);
            closeDoors();
        }
        openDoors();
        dropOffAtCurrentFloor();
        closeDoors();
    }

    private void boardCompatiblePassengers(Direction direction, int routeEnd)
            throws InterruptedException {
        List<Passenger> snapshot = new ArrayList<>(queue);
        for (Passenger p : snapshot) {
            boolean sameFloor = p.from() == floor;
            boolean sameDirection = p.direction() == direction;
            boolean destinationOnRoute = direction == Direction.UP
                    ? p.to() <= routeEnd : p.to() >= routeEnd;
            if (sameFloor && sameDirection && destinationOnRoute && queue.remove(p)) {
                if (tryBoard(p)) {
                    log("попутная посадка пассажира " + p.id());
                    Thread.sleep(doorDelay);
                } else {
                    rejected++;
                    log("отказ пассажиру " + p.id() + ": превышение грузоподъёмности");
                }
            }
        }
    }

    private boolean tryBoard(Passenger p) throws InterruptedException {
        // Проверка суммарного веса выполняется непосредственно перед посадкой.
        if (currentWeight + p.weight() > capacity) return false;
        currentWeight += p.weight();
        onboard.add(p);
        long wait = p.waitingMillis();
        totalWait.add(wait);
        maxWait = Math.max(maxWait, wait);
        log("пассажир " + p.id() + " вошёл; нагрузка " + currentWeight + "/" + capacity + " кг");
        Thread.sleep(doorDelay);
        return true;
    }

    private void dropOffAtCurrentFloor() {
        Iterator<Passenger> iterator = onboard.iterator();
        while (iterator.hasNext()) {
            Passenger p = iterator.next();
            if (p.to() == floor) {
                currentWeight -= p.weight();
                served++;
                iterator.remove();
                log("пассажир " + p.id() + " вышел на этаже " + floor);
            }
        }
    }

    private void moveTo(int target) throws InterruptedException {
        while (floor != target) {
            Direction d = target > floor ? Direction.UP : Direction.DOWN;
            moveOneFloor(d);
        }
    }

    private void moveOneFloor(Direction direction) throws InterruptedException {
        state = direction == Direction.UP
                ? ElevatorState.MOVING_UP : ElevatorState.MOVING_DOWN;
        floor += direction == Direction.UP ? 1 : -1;
        Thread.sleep(floorDelay);
        log("прибыл на этаж " + floor);
    }

    private void openDoors() throws InterruptedException {
        state = ElevatorState.DOORS_OPEN;
        log("двери открываются");
        Thread.sleep(doorDelay);
    }

    private void closeDoors() throws InterruptedException {
        log("двери закрываются");
        Thread.sleep(doorDelay);
        state = ElevatorState.IDLE;
    }

    void stopAfterQueue() { acceptingWork = false; }
    Stats stats() { return new Stats(served, rejected, totalWait.sum(), maxWait); }
    private void log(String message) {
        System.out.printf("[%s] %s%n", getName(), message);
    }

    static final class Stats {
        final int served, rejected;
        final long totalWaitMillis, maxWaitMillis;
        Stats(int served, int rejected, long totalWaitMillis, long maxWaitMillis) {
            this.served = served;
            this.rejected = rejected;
            this.totalWaitMillis = totalWaitMillis;
            this.maxWaitMillis = maxWaitMillis;
        }
    }
}
