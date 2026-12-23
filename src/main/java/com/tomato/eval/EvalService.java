package com.tomato.eval;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.eval.dto.EvalActorsRequest;
import com.tomato.eval.dto.EvalActorsResponse;
import com.tomato.rider.RiderLocationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class EvalService {

    private static final int DEFAULT_RIDER_CAPACITY = 2;

    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final RiderLocationService riderLocationService;

    public EvalService(UserRepository userRepository, JwtService jwtService, RiderLocationService riderLocationService) {
        this.userRepository = userRepository;
        this.jwtService = jwtService;
        this.riderLocationService = riderLocationService;
    }

    /**
     * Bulk-creates eval actors without BCrypt hashing (they never log in with passwords).
     * Saves the starting "near" coordinates on restaurants and riders for dispatch and Step 3 Redis seeding.
     */
    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest request) {
        int capacity = request.riderCapacity() != null ? request.riderCapacity() : DEFAULT_RIDER_CAPACITY;
        double lat = request.near().lat();
        double lng = request.near().lng();
        String batchId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        List<User> riderUsers = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            riderUsers.add(new User(
                    "Eval Rider " + (i + 1),
                    "eval-rider-" + batchId + "-" + (i + 1) + "@eval.local",
                    User.NO_PASSWORD_LOGIN,
                    Role.RIDER,
                    capacity,
                    lat,
                    lng
            ));
        }

        List<User> restaurantUsers = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            restaurantUsers.add(new User(
                    "Eval Restaurant " + (i + 1),
                    "eval-restaurant-" + batchId + "-" + (i + 1) + "@eval.local",
                    User.NO_PASSWORD_LOGIN,
                    Role.RESTAURANT,
                    null,
                    lat,
                    lng
            ));
        }

        List<User> customerUsers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            customerUsers.add(new User(
                    "Eval Customer " + (i + 1),
                    "eval-customer-" + batchId + "-" + (i + 1) + "@eval.local",
                    User.NO_PASSWORD_LOGIN,
                    Role.CUSTOMER,
                    null,
                    null,
                    null
            ));
        }

        List<User> all = new ArrayList<>(riderUsers.size() + restaurantUsers.size() + customerUsers.size());
        all.addAll(riderUsers);
        all.addAll(restaurantUsers);
        all.addAll(customerUsers);
        userRepository.saveAll(all);

        for (User riderUser : riderUsers) {
            riderLocationService.updateLocation(riderUser.getId(), lat, lng);
        }

        List<EvalActorsResponse.RiderActor> riders = riderUsers.stream()
                .map(u -> new EvalActorsResponse.RiderActor(u.getId(), jwtService.generateToken(u), u.getCapacity()))
                .toList();
        List<EvalActorsResponse.BasicActor> restaurants = restaurantUsers.stream()
                .map(u -> new EvalActorsResponse.BasicActor(u.getId(), jwtService.generateToken(u)))
                .toList();
        List<EvalActorsResponse.BasicActor> customers = customerUsers.stream()
                .map(u -> new EvalActorsResponse.BasicActor(u.getId(), jwtService.generateToken(u)))
                .toList();

        return new EvalActorsResponse(riders, restaurants, customers);
    }
}
