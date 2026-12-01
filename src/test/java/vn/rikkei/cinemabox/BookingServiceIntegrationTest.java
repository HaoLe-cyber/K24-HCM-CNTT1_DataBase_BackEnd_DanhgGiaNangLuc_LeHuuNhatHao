package vn.rikkei.cinemabox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import vn.rikkei.cinemabox.booking.BookingRepository;
import vn.rikkei.cinemabox.customer.Customer;
import vn.rikkei.cinemabox.customer.CustomerRepository;
import vn.rikkei.cinemabox.movie.Movie;
import vn.rikkei.cinemabox.movie.MovieRepository;
import vn.rikkei.cinemabox.showtime.Room;
import vn.rikkei.cinemabox.showtime.RoomRepository;
import vn.rikkei.cinemabox.showtime.Showtime;
import vn.rikkei.cinemabox.showtime.ShowtimeRepository;

@SpringBootTest
@AutoConfigureMockMvc
class BookingServiceIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private MovieRepository movieRepository;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private ShowtimeRepository showtimeRepository;

    @Autowired
    private BookingRepository bookingRepository;

    private Showtime createTestShowtime(long price, int seats) {
        Movie movie = movieRepository.findAll().get(0);
        Room room = roomRepository.findAll().get(0);
        Showtime s = new Showtime();
        s.setMovie(movie);
        s.setRoom(room);
        s.setStartTime(LocalDateTime.of(2026, 12, 12, 19, 30));
        s.setPrice(price);
        s.setAvailableSeats(seats);
        return showtimeRepository.save(s);
    }

    private Customer createTestCustomer(String email, String level) {
        Customer c = new Customer();
        c.setFullName("Khách Kiểm Thử");
        c.setEmail(email);
        c.setMemberLevel(level);
        c.setCreatedAt(LocalDateTime.now());
        return customerRepository.save(c);
    }

    @Test
    void goldMember_shouldReceive5PercentDiscountAndCancelRestoresSeats() throws Exception {
        Customer goldCustomer = createTestCustomer("gold_member@example.com", "GOLD");
        // Giá 100.001 x 1 vé = 100.001 -> giảm 5% làm tròn xuống = 95.000
        Showtime showtime = createTestShowtime(100_001L, 10);

        String reqBody = """
                {"customerId": %d, "showtimeId": %d, "quantity": 1}
                """.formatted(goldCustomer.getId(), showtime.getId());

        MvcResult createResult = mockMvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalAmount").value(95000))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.paymentRef").isNotEmpty())
                .andReturn();

        Showtime afterBook = showtimeRepository.findById(showtime.getId()).orElseThrow();
        assertEquals(9, afterBook.getAvailableSeats());

        JsonNode json = objectMapper.readTree(createResult.getResponse().getContentAsString());
        long bookingId = json.get("id").asLong();

        // Huỷ vé hợp lệ -> trả 200 và hoàn lại 1 ghế
        mockMvc.perform(post("/api/bookings/" + bookingId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        Showtime afterCancel = showtimeRepository.findById(showtime.getId()).orElseThrow();
        assertEquals(10, afterCancel.getAvailableSeats());

        // Huỷ lại lần 2 -> trả 409 INVALID_STATE
        mockMvc.perform(post("/api/bookings/" + bookingId + "/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("INVALID_STATE"));
    }

    @Test
    void paymentFailed_shouldReturn402AndRollbackSeatsAndBooking() throws Exception {
        Customer customer = createTestCustomer("payment_fail@example.com", "STANDARD");
        // 300.000 x 4 vé = 1.200.000 > 1.000.000 -> FakePaymentGateway từ chối
        Showtime showtime = createTestShowtime(300_000L, 12);
        long bookingsBefore = bookingRepository.count();

        String reqBody = """
                {"customerId": %d, "showtimeId": %d, "quantity": 4}
                """.formatted(customer.getId(), showtime.getId());

        mockMvc.perform(post("/api/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error").value("PAYMENT_FAILED"));

        Showtime reloaded = showtimeRepository.findById(showtime.getId()).orElseThrow();
        assertEquals(12, reloaded.getAvailableSeats());
        assertEquals(bookingsBefore, bookingRepository.count());
    }

    @Test
    void concurrentBookings_mixedWithPaymentFailures_shouldNeverOversell() throws Exception {
        Customer customer = createTestCustomer("concurrent_mix@example.com", "STANDARD");
        // Suất chiếu chỉ có 5 ghế, giá 300.000/vé
        Showtime showtime = createTestShowtime(300_000L, 5);
        long bookingsBefore = bookingRepository.count();

        int totalThreads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch ready = new CountDownLatch(totalThreads);
        CountDownLatch start = new CountDownLatch(1);

        AtomicInteger count201 = new AtomicInteger();
        AtomicInteger count409 = new AtomicInteger();
        AtomicInteger count402 = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < totalThreads; i++) {
                // 8 luồng đặt 1 vé (300.000đ), 2 luồng đặt 4 vé (1.200.000đ -> bị 402 hoặc 409)
                final int qty = (i < 8) ? 1 : 4;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    String payload = """
                            {"customerId": %d, "showtimeId": %d, "quantity": %d}
                            """.formatted(customer.getId(), showtime.getId(), qty);

                    MvcResult res = mockMvc.perform(post("/api/bookings")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andReturn();

                    int status = res.getResponse().getStatus();
                    if (status == 201) {
                        count201.incrementAndGet();
                    } else if (status == 409) {
                        count409.incrementAndGet();
                    } else if (status == 402) {
                        count402.incrementAndGet();
                    } else {
                        fail("Mã HTTP không mong đợi: " + status);
                    }
                    return null;
                }));
            }

            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
        }

        Showtime reloaded = showtimeRepository.findById(showtime.getId()).orElseThrow();
        assertEquals(5, count201.get());
        assertEquals(0, reloaded.getAvailableSeats());
        assertEquals(bookingsBefore + 5, bookingRepository.count());
        assertEquals(totalThreads, count201.get() + count409.get() + count402.get());
    }
}