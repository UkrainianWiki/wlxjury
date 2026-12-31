package ua.org.wikimedia.wlx.jury

case class Category(id: Long, title: String)

case class CategoryLink(categoryId: Long, pageId: Long)
