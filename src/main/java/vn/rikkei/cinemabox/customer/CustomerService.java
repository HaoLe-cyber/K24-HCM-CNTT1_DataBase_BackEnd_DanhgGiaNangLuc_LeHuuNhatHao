package vn.rikkei.cinemabox.customer;

import java.time.LocalDateTime;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.cinemabox.common.BadRequestException;
import vn.rikkei.cinemabox.common.ConflictException;
import vn.rikkei.cinemabox.common.PageResponse;
import vn.rikkei.cinemabox.common.ResourceNotFoundException;

@Service
public class CustomerService {
    private final CustomerRepository customerRepository;

    public CustomerService(CustomerRepository customerRepository) {
        this.customerRepository = customerRepository;
    }

    @Transactional
    public CustomerResponse create(CreateCustomerRequest req) {
        String normalizedEmail = req.email().trim();
        if (customerRepository.existsByEmail(normalizedEmail)) {
            throw new ConflictException("Email đã tồn tại trong hệ thống: " + normalizedEmail);
        }

        Customer customer = new Customer();
        customer.setFullName(req.fullName().trim());
        customer.setEmail(normalizedEmail);
        customer.setPhone(req.phone());
        customer.setMemberLevel(req.memberLevel() != null ? req.memberLevel() : "STANDARD");
        if (customer.getCreatedAt() == null) {
            customer.setCreatedAt(LocalDateTime.now());
        }

        Customer saved = customerRepository.save(customer);
        return CustomerResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public CustomerResponse getById(Long id) {
        Customer customer = customerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy khách hàng id=" + id));
        return CustomerResponse.from(customer);
    }

    @Transactional(readOnly = true)
    public PageResponse<CustomerResponse> list(int page, int size, String memberLevel) {
        if (page < 0) {
            throw new BadRequestException("Tham số page không được âm");
        }
        if (size < 1 || size > 25) {
            throw new BadRequestException("Tham số size phải nằm trong khoảng từ 1 đến 25");
        }
        if (memberLevel != null && !"STANDARD".equals(memberLevel) && !"GOLD".equals(memberLevel)) {
            throw new BadRequestException("Tham số memberLevel chỉ nhận STANDARD hoặc GOLD");
        }

        Pageable pageable = PageRequest.of(page, size, Sort.by("id").ascending());
        Page<Customer> result = (memberLevel != null)
                ? customerRepository.findByMemberLevel(memberLevel, pageable)
                : customerRepository.findAll(pageable);

        return PageResponse.from(result.map(CustomerResponse::from));
    }
}