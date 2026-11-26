-- Menus are defined in the frontend (frontend/lib/nav.ts) and access is enforced by the API.
-- These early tables were never read by the app and only held a partial stub, so drop them.
DROP TABLE IF EXISTS role_menu_items;
DROP TABLE IF EXISTS nav_menus;
