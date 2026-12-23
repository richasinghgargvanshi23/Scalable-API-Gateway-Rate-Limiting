package com.richasingh.apigateway.admin.security;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Loads administrators from {@code admin_users} for password verification.
 */
@Service
public class AdminUserDetailsService implements UserDetailsService {

    private final AdminUserRepository adminUsers;

    public AdminUserDetailsService(AdminUserRepository adminUsers) {
        this.adminUsers = adminUsers;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        return adminUsers.findByUsername(AdminUser.normalizeUsername(username))
                .map(admin -> User.withUsername(admin.getUsername())
                        .password(admin.getPasswordHash())
                        .roles(admin.getRole().name())
                        .disabled(!admin.isEnabled())
                        .build())
                // The message never contains the username, so it cannot leak into logs.
                .orElseThrow(() -> new UsernameNotFoundException("Unknown administrator"));
    }
}
