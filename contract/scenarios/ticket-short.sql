update pt_tickets set expired_on = date_add(curdate(), interval 3 day) where id = 4;
