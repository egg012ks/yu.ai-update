// 定义一个结构体
struct Person {
    name: String,
    age: u32,
}

// 为结构体实现方法
impl Person {
    // 关联函数（类似构造函数）
    fn new(name: &str, age: u32) -> Self {
        Person {
            name: name.to_string(),
            age,
        }
    }

    // 方法：返回自我介绍
    fn introduce(&self) -> String {
        format!("大家好，我叫{}，今年{}岁。", self.name, self.age)
    }

    // 方法：过生日
    fn have_birthday(&mut self) {
        self.age += 1;
        println!("🎂 {} 过生日啦！现在 {} 岁。", self.name, self.age);
    }
}

// 主函数：程序入口
fn main() {
    // 打印 Hello World
    println!("Hello, Rust! 🦀");

    // 创建可变变量
    let mut count = 0;

    // while 循环
    while count < 3 {
        count += 1;
        println!("计数：{}", count);
    }

    // 使用结构体
    let mut person = Person::new("小明", 18);
    println!("{}", person.introduce());

    person.have_birthday();
    println!("{}", person.introduce());

    // for 循环遍历范围
    for i in 1..=5 {
        println!("平方：{}² = {}", i, i * i);
    }
}
