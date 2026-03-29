import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class MmapPageFaultBenchmark {
    private static final long FILE_SIZE = 100 * 1024 * 1024; // 100 МБ
    private static final int PAGE_SIZE = 4096;              // размер страницы в байтах
    private static final int NUM_ACCESSES = 1000;           // количество обращаемых страниц
    private static final int NUM_RUNS = 5;                  // количество запусков для усреднения

    public static void main(String[] args) {
        // Очистка page cache перед началом работы (требуются права root)
        clearPageCache();

        // Списки для накопления результатов
        List<Long> firstAccessTimes = new ArrayList<>();
        List<Long> secondAccessTimes = new ArrayList<>();
        List<long[]> firstFaultsList = new ArrayList<>();
        List<long[]> secondFaultsList = new ArrayList<>();

        for (int run = 0; run < NUM_RUNS; run++) {
            System.out.println("=== Запуск " + (run + 1) + " ===");
            Path tempFile = null;
            try {
                // Создание временного файла
                tempFile = Files.createTempFile("mmap_bench", ".bin");
                System.out.println("Создан файл: " + tempFile);

                // Заполнение файла случайными данными
                createRandomFile(tempFile, FILE_SIZE);

                // Очистка page cache после записи файла (чтобы данные гарантированно не были в кэше)
                clearPageCache();

                // Отображение файла в память (mmap)
                try (RandomAccessFile raf = new RandomAccessFile(tempFile.toFile(), "rw");
                     FileChannel channel = raf.getChannel()) {
                    MappedByteBuffer buffer = channel.map(FileChannel.MapMode.READ_WRITE, 0, FILE_SIZE);

                    int numPages = (int) (FILE_SIZE / PAGE_SIZE);
                    // Генерация 1000 уникальных случайных индексов страниц
                    List<Integer> pages = generateRandomPages(numPages, NUM_ACCESSES);
                    // Перемешивание для получения случайного порядка обращений
                    Collections.shuffle(pages, ThreadLocalRandom.current());

                    // ---- ПЕРВОЕ ОБРАЩЕНИЕ ----
                    long[] faultsBefore = getPageFaults();
                    long start = System.nanoTime();
                    accessPages(buffer, PAGE_SIZE, pages);
                    long end = System.nanoTime();
                    long[] faultsAfter = getPageFaults();

                    long duration1 = end - start;
                    long minor1 = faultsAfter[0] - faultsBefore[0];
                    long major1 = faultsAfter[1] - faultsBefore[1];

                    firstAccessTimes.add(duration1);
                    firstFaultsList.add(new long[]{minor1, major1});

                    System.out.printf("Первое обращение: время = %.3f мс, minor faults = %d, major faults = %d%n",
                            duration1 / 1e6, minor1, major1);

                    // ---- ВТОРОЕ ОБРАЩЕНИЕ (повторное, тот же порядок) ----
                    faultsBefore = getPageFaults();
                    start = System.nanoTime();
                    accessPages(buffer, PAGE_SIZE, pages);
                    end = System.nanoTime();
                    faultsAfter = getPageFaults();

                    long duration2 = end - start;
                    long minor2 = faultsAfter[0] - faultsBefore[0];
                    long major2 = faultsAfter[1] - faultsBefore[1];

                    secondAccessTimes.add(duration2);
                    secondFaultsList.add(new long[]{minor2, major2});

                    System.out.printf("Второе обращение: время = %.3f мс, minor faults = %d, major faults = %d%n",
                            duration2 / 1e6, minor2, major2);
                }

                // Удаление временного файла
                Files.deleteIfExists(tempFile);
                System.out.println("Файл удалён: " + tempFile);

            } catch (Exception e) {
                e.printStackTrace();
                if (tempFile != null) {
                    try {
                        Files.deleteIfExists(tempFile);
                    } catch (IOException ex) {
                        ex.printStackTrace();
                    }
                }
            }
            System.out.println();
        }

        // Вычисление средних значений
        double avgFirstTime = firstAccessTimes.stream().mapToLong(Long::longValue).average().orElse(0) / 1e6;
        double avgSecondTime = secondAccessTimes.stream().mapToLong(Long::longValue).average().orElse(0) / 1e6;
        long avgFirstMinor = (long) firstFaultsList.stream().mapToLong(arr -> arr[0]).average().orElse(0);
        long avgFirstMajor = (long) firstFaultsList.stream().mapToLong(arr -> arr[1]).average().orElse(0);
        long avgSecondMinor = (long) secondFaultsList.stream().mapToLong(arr -> arr[0]).average().orElse(0);
        long avgSecondMajor = (long) secondFaultsList.stream().mapToLong(arr -> arr[1]).average().orElse(0);

        System.out.println("===== СРЕДНИЕ РЕЗУЛЬТАТЫ =====");
        System.out.printf("Первое обращение: время = %.3f мс, minor faults = %d, major faults = %d%n",
                avgFirstTime, avgFirstMinor, avgFirstMajor);
        System.out.printf("Второе обращение: время = %.3f мс, minor faults = %d, major faults = %d%n",
                avgSecondTime, avgSecondMinor, avgSecondMajor);
        System.out.println("\nОбъяснение: повторное обращение происходит быстрее, потому что все запрошенные страницы");
        System.out.println("уже находятся в page cache (кэше страниц ядра). При первом обращении страницы подгружаются");
        System.out.println("с диска (major faults), при повторном они считываются из кэша (minor faults).");
    }

    /**
     * Создаёт файл заданного размера, заполняя его случайными байтами.
     */
    private static void createRandomFile(Path path, long size) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(path.toFile());
             BufferedOutputStream bos = new BufferedOutputStream(fos)) {
            byte[] buffer = new byte[1024 * 1024]; // 1 МБ
            ThreadLocalRandom random = ThreadLocalRandom.current();
            long remaining = size;
            while (remaining > 0) {
                int toWrite = (int) Math.min(buffer.length, remaining);
                // Создаём временный массив нужного размера и заполняем его случайными байтами
                byte[] chunk = new byte[toWrite];
                random.nextBytes(chunk);
                bos.write(chunk);
                remaining -= toWrite;
            }
            bos.flush();
        }
    }

    /**
     * Генерирует список из count уникальных случайных индексов страниц (в диапазоне [0, numPages-1]).
     * Возвращаемый список уже перемешан.
     */
    private static List<Integer> generateRandomPages(int numPages, int count) {
        if (count > numPages) {
            throw new IllegalArgumentException("Количество страниц не может превышать общее число страниц");
        }
        List<Integer> allPages = new ArrayList<>(numPages);
        for (int i = 0; i < numPages; i++) {
            allPages.add(i);
        }
        Collections.shuffle(allPages, ThreadLocalRandom.current());
        // Выбираем первые count элементов и ещё раз перемешиваем
        List<Integer> selected = new ArrayList<>(allPages.subList(0, count));
        Collections.shuffle(selected, ThreadLocalRandom.current());
        return selected;
    }

    /**
     * Обращается к каждой странице из списка, читая первый байт страницы.
     * Это вызывает загрузку страницы, если она ещё не находится в физической памяти.
     */
    private static void accessPages(MappedByteBuffer buffer, int pageSize, List<Integer> pageIndices) {
        for (int page : pageIndices) {
            buffer.get(page * pageSize); // чтение первого байта страницы
        }
    }

    /**
     * Возвращает текущее количество minor и major page faults для процесса.
     * Данные считываются из /proc/self/stat.
     * @return массив [minorFaults, majorFaults]
     */
    private static long[] getPageFaults() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/stat"))) {
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("Не удалось прочитать /proc/self/stat");
            }
            String[] fields = line.split("\\s+");
            // поля: 10-е — minor faults, 12-е — major faults (индексация с 0)
            if (fields.length <= 11) {
                throw new IOException("Неожиданный формат /proc/self/stat");
            }
            long minor = Long.parseLong(fields[9]);
            long major = Long.parseLong(fields[11]);
            return new long[]{minor, major};
        } catch (IOException | NumberFormatException e) {
            e.printStackTrace();
            return new long[]{0, 0};
        }
    }

    /**
     * Пытается очистить page cache, записывая 1 в /proc/sys/vm/drop_caches.
     * Для успешного выполнения требуются права root.
     */
    private static void clearPageCache() {
        try {
            ProcessBuilder pb = new ProcessBuilder("sh", "-c", "echo 1 | sudo tee /proc/sys/vm/drop_caches");
            Process process = pb.start();
            int exitCode = process.waitFor();
            if (exitCode == 0) {
                System.out.println("Page cache очищен.");
            } else {
                System.err.println("Не удалось очистить page cache. Код возврата: " + exitCode);
                System.err.println("Возможно, требуется запуск программы с правами root или ручная очистка:");
                System.err.println("echo 1 | sudo tee /proc/sys/vm/drop_caches");
            }
        } catch (IOException | InterruptedException e) {
            System.err.println("Ошибка при очистке page cache: " + e.getMessage());
            System.err.println("Возможно, требуется запуск программы с правами root или ручная очистка.");
        }
    }
}